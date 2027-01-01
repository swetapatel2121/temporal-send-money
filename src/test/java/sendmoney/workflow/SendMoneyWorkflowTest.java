package sendmoney.workflow;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.TestWorkflowExtension;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.InOrder;
import sendmoney.model.ActivitiesInput.AddNotificationActivityInput;
import sendmoney.model.ActivitiesInput.DepositActivityInput;
import sendmoney.model.ActivitiesInput.WithdrawActivityInput;
import sendmoney.model.SendMoneyWorkflowInput;
import sendmoney.model.SendMoneyWorkflowOutput;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.withSettings;

// Each test gets a fresh time-skipping test environment, so the waits take no real time.
// A workflow whose task keeps failing would make a test wait forever, so each test gives up after 30 seconds.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SendMoneyWorkflowTest {

    // 50 from Sweta to Sam. The money is on its way for 5 seconds, and there are 2 minutes to confirm.
    private static final SendMoneyWorkflowInput INPUT = new SendMoneyWorkflowInput("Sweta", "Sam", 50, 5000, 120_000);

    // A mock instead of the real activities, so the tests need no bank and can check the calls.
    // Temporal needs it made without copying the interface's annotations.
    private static final SendMoneyActivities activities =
            mock(SendMoneyActivities.class, withSettings().withoutAnnotations());

    @RegisterExtension
    public static final TestWorkflowExtension testWorkflowExtension =
            TestWorkflowExtension.newBuilder()
                    .setWorkflowTypes(SendMoneyWorkflowImpl.class)
                    .setActivityImplementations(activities)
                    .build();

    @BeforeEach
    void setUp() {
        reset(activities);
    }

    @Test
    public void movesTheMoneyThenNotifiesBoth(SendMoneyWorkflow workflow) {
        WorkflowExecution transfer = WorkflowClient.start(workflow::run, INPUT);
        workflow.confirm();
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("arrived", output.status());

        String runId = transfer.getRunId();
        InOrder inOrder = inOrder(activities);
        inOrder.verify(activities).withdraw(new WithdrawActivityInput("Sweta", runId + "-withdraw", 50));
        inOrder.verify(activities).deposit(new DepositActivityInput("Sam", runId + "-deposit", 50));
        inOrder.verify(activities).addNotification(
                new AddNotificationActivityInput("Sweta", runId + "-notification-Sweta", "Sweta sent 50 to Sam"));
        inOrder.verify(activities).addNotification(
                new AddNotificationActivityInput("Sam", runId + "-notification-Sam", "Sweta sent 50 to Sam"));
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    public void theMoneyIsOnItsWayFor5Seconds(SendMoneyWorkflow workflow, TestWorkflowEnvironment testEnv) {
        WorkflowClient.start(workflow::run, INPUT);
        workflow.confirm();

        testEnv.sleep(Duration.ofSeconds(4));
        verify(activities).withdraw(any());
        verify(activities, never()).deposit(any());

        WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);
        verify(activities).deposit(any());
    }

    @Test
    public void keepsTryingWhileSamsBankIsDown(SendMoneyWorkflow workflow, TestWorkflowEnvironment testEnv) {
        // The first 20 tries fail, then the bank is back.
        AtomicInteger tries = new AtomicInteger();
        AtomicLong arrivedAt = new AtomicLong();
        doAnswer(call -> {
            if (tries.incrementAndGet() <= 20) throw new IllegalStateException("Sam's bank is down");
            arrivedAt.set(testEnv.currentTimeMillis());
            return null;
        }).when(activities).deposit(any());

        long startedAt = testEnv.currentTimeMillis();
        WorkflowExecution transfer = WorkflowClient.start(workflow::run, INPUT);
        workflow.confirm();
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("arrived", output.status());
        // Every try has the same ID, so the bank can tell it's the same deposit.
        verify(activities, times(21)).deposit(new DepositActivityInput("Sam", transfer.getRunId() + "-deposit", 50));
        // The money was only taken once.
        verify(activities, times(1)).withdraw(any());
        // 5 seconds on its way, then 20 waits of 2 seconds at most.
        long tookMs = arrivedAt.get() - startedAt;
        assertTrue(tookMs < 50_000, "took " + tookMs + " ms");
    }

    // ---- "Is this you?" ----

    @Test
    public void nothingMovesUntilItsConfirmed(SendMoneyWorkflow workflow, TestWorkflowEnvironment testEnv) {
        WorkflowClient.start(workflow::run, INPUT);

        testEnv.sleep(Duration.ofSeconds(119));
        verifyNoInteractions(activities);

        workflow.confirm();
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);
        assertEquals("arrived", output.status());
    }

    @Test
    public void expiresIfNobodyAnswers(SendMoneyWorkflow workflow) {
        SendMoneyWorkflowOutput output = workflow.run(INPUT);

        assertEquals("expired", output.status());
        verifyNoInteractions(activities);
    }

    @Test
    public void cancellingMovesNothing(SendMoneyWorkflow workflow) {
        WorkflowClient.start(workflow::run, INPUT);
        workflow.cancel();
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("cancelled", output.status());
        verifyNoInteractions(activities);
    }

    // Both answers are sent while no worker is running. Temporal keeps them until there is one.
    // The "yes" came first, so it counts, and the "no" after it doesn't.
    @Test
    public void theFirstAnswerCountsEvenIfNoWorkerIsRunning() {
        try (TestWorkflowEnvironment testEnv = TestWorkflowEnvironment.newInstance()) {
            Worker worker = testEnv.newWorker("send-money");
            worker.registerWorkflowImplementationTypes(SendMoneyWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);

            SendMoneyWorkflow workflow = testEnv.getWorkflowClient().newWorkflowStub(
                    SendMoneyWorkflow.class, WorkflowOptions.newBuilder().setTaskQueue("send-money").build());
            WorkflowClient.start(workflow::run, INPUT);
            workflow.confirm();
            workflow.cancel();

            testEnv.start(); // the worker only starts now
            SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);
            assertEquals("arrived", output.status());
        }
    }

    // ---- when the bank refuses ----

    @Test
    public void refundsIfSamsBankRefusesTheMoney(SendMoneyWorkflow workflow) {
        doThrow(ApplicationFailure.newNonRetryableFailure("Sam's account is closed", "Refused"))
                .when(activities).deposit(argThat(deposit -> deposit.name().equals("Sam")));

        WorkflowExecution transfer = WorkflowClient.start(workflow::run, INPUT);
        workflow.confirm();
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("refunded", output.status());

        // Sweta gets the money back and is told about it. Sam isn't told anything.
        String runId = transfer.getRunId();
        InOrder inOrder = inOrder(activities);
        inOrder.verify(activities).withdraw(new WithdrawActivityInput("Sweta", runId + "-withdraw", 50));
        inOrder.verify(activities).deposit(new DepositActivityInput("Sam", runId + "-deposit", 50));
        inOrder.verify(activities).deposit(new DepositActivityInput("Sweta", runId + "-deposit-refunded", 50));
        inOrder.verify(activities).addNotification(new AddNotificationActivityInput(
                "Sweta", runId + "-notification-refund", "Sam's bank refused the money, so you got your 50 back"));
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    public void stopsIfTheresNotEnoughMoney(SendMoneyWorkflow workflow) {
        doThrow(ApplicationFailure.newNonRetryableFailure("Not enough money", "Refused"))
                .when(activities).withdraw(any());

        WorkflowClient.start(workflow::run, INPUT);
        workflow.confirm();
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("not-enough-money", output.status());
        verify(activities, times(1)).withdraw(any());
        verifyNoMoreInteractions(activities);
    }

    // ---- IDs ----

    // Every transfer has the workflow ID "send-money". If the bank IDs were made from that instead of the run ID,
    // the bank would think the second transfer was the first one again, and not move the money.
    @Test
    public void everyTransferHasItsOwnIds(WorkflowClient client, Worker worker) {
        WorkflowOptions options = WorkflowOptions.newBuilder()
                .setWorkflowId("send-money")
                .setTaskQueue(worker.getTaskQueue())
                .build();

        SendMoneyWorkflow first = client.newWorkflowStub(SendMoneyWorkflow.class, options);
        WorkflowExecution firstTransfer = WorkflowClient.start(first::run, INPUT);
        first.confirm();
        WorkflowStub.fromTyped(first).getResult(SendMoneyWorkflowOutput.class);

        SendMoneyWorkflow second = client.newWorkflowStub(SendMoneyWorkflow.class, options);
        WorkflowExecution secondTransfer = WorkflowClient.start(second::run, INPUT);
        second.confirm();
        WorkflowStub.fromTyped(second).getResult(SendMoneyWorkflowOutput.class);

        verify(activities).withdraw(new WithdrawActivityInput("Sweta", firstTransfer.getRunId() + "-withdraw", 50));
        verify(activities).withdraw(new WithdrawActivityInput("Sweta", secondTransfer.getRunId() + "-withdraw", 50));
    }
}
