package sendmoney.workflow;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

// Each test gets a fresh time-skipping test environment, so the waits take no real time.
// A workflow whose task keeps failing would make a test wait forever, so each test gives up after 30 seconds.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SendMoneyWorkflowTest {

    private static final SendMoneyWorkflowInput INPUT = new SendMoneyWorkflowInput("Sweta", "Sam", 50, 5000);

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
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("Done", output.status());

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
        SendMoneyWorkflowOutput output = WorkflowStub.fromTyped(workflow).getResult(SendMoneyWorkflowOutput.class);

        assertEquals("Done", output.status());
        // Every try has the same ID, so the bank can tell it's the same deposit.
        verify(activities, times(21)).deposit(new DepositActivityInput("Sam", transfer.getRunId() + "-deposit", 50));
        // The money was only taken once.
        verify(activities, times(1)).withdraw(any());
        // 5 seconds on its way, then 20 waits of 2 seconds at most.
        long tookMs = arrivedAt.get() - startedAt;
        assertTrue(tookMs < 50_000, "took " + tookMs + " ms");
    }

    @Test
    public void stopsIfTheMoneyCantBeTaken(SendMoneyWorkflow workflow) {
        doThrow(ApplicationFailure.newNonRetryableFailure("Not enough money", "Refused"))
                .when(activities).withdraw(any());

        assertThrows(WorkflowFailedException.class, () -> workflow.run(INPUT));

        verify(activities, times(1)).withdraw(any());
        verify(activities, never()).deposit(any());
        verify(activities, never()).addNotification(any());
    }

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
        WorkflowStub.fromTyped(first).getResult(SendMoneyWorkflowOutput.class);

        SendMoneyWorkflow second = client.newWorkflowStub(SendMoneyWorkflow.class, options);
        WorkflowExecution secondTransfer = WorkflowClient.start(second::run, INPUT);
        WorkflowStub.fromTyped(second).getResult(SendMoneyWorkflowOutput.class);

        verify(activities).withdraw(new WithdrawActivityInput("Sweta", firstTransfer.getRunId() + "-withdraw", 50));
        verify(activities).withdraw(new WithdrawActivityInput("Sweta", secondTransfer.getRunId() + "-withdraw", 50));
    }
}
