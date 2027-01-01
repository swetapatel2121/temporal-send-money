package sendmoney.server;

import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.WorkflowExecutionStatus;
import io.temporal.api.failure.v1.Failure;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflow.v1.PendingActivityInfo;
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionResponse;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.converter.DefaultDataConverter;
import sendmoney.SendMoneyWorker;
import sendmoney.model.SendMoneyWorkflowInput;
import sendmoney.model.SendMoneyWorkflowOutput;
import sendmoney.workflow.SendMoneyWorkflow;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

// Starts transfers, answers "Is this you?", and reads how the transfer is going. Everything here talks to the
// Temporal server and never to the worker, so it all works while the worker is dead.
class Transfers {
    // There's one transfer at a time, always with this ID. Temporal refuses a second one while it's running.
    private static final String WORKFLOW_ID = "send-money";

    private final WorkflowClient client;
    private final long onItsWayMs;
    private final long confirmMs;

    // A transfer from before a reset, or from before this server started, isn't shown anymore.
    private String hiddenRunId;
    private boolean firstLook = true;

    Transfers(WorkflowClient client, long onItsWayMs, long confirmMs) {
        this.client = client;
        this.onItsWayMs = onItsWayMs;
        this.confirmMs = confirmMs;
    }

    void start(String from, String to, int amount) {
        SendMoneyWorkflow workflow = client.newWorkflowStub(SendMoneyWorkflow.class, WorkflowOptions.newBuilder()
                .setWorkflowId(WORKFLOW_ID)
                .setTaskQueue(SendMoneyWorker.TASK_QUEUE)
                .build());
        try {
            WorkflowClient.start(workflow::run, new SendMoneyWorkflowInput(from, to, amount, onItsWayMs, confirmMs));
        } catch (WorkflowExecutionAlreadyStarted e) {
            throw new ApiException(409, "There's already a transfer going on");
        }
    }

    void confirm() {
        answer(SendMoneyWorkflow::confirm);
    }

    void cancel() {
        answer(SendMoneyWorkflow::cancel);
    }

    private void answer(Consumer<SendMoneyWorkflow> signal) {
        ApiException notWaiting = new ApiException(409, "There's no transfer waiting for an answer");
        Transfer transfer = current();
        if (transfer == null || !transfer.status().equals("confirming")) throw notWaiting;
        try {
            signal.accept(client.newWorkflowStub(SendMoneyWorkflow.class, WORKFLOW_ID));
        } catch (WorkflowNotFoundException endedJustNow) {
            throw notWaiting;
        }
    }

    // Stops the transfer if it's still going, and doesn't show it anymore.
    synchronized void reset() {
        try {
            client.newUntypedWorkflowStub(WORKFLOW_ID).terminate("Reset");
        } catch (WorkflowNotFoundException nothingToStop) {
            // It already ended, or there hasn't been one.
        }
        firstLook = false;
        hiddenRunId = describe().map(Transfers::runId).orElse(null);
    }

    // The latest transfer, or null if there isn't one to show.
    synchronized Transfer current() {
        DescribeWorkflowExecutionResponse description = describe().orElse(null);
        if (description == null) return null;

        WorkflowExecutionStatus status = description.getWorkflowExecutionInfo().getStatus();
        boolean running = status == WorkflowExecutionStatus.WORKFLOW_EXECUTION_STATUS_RUNNING;
        if (firstLook && !running) hiddenRunId = runId(description);
        firstLook = false;
        if (runId(description).equals(hiddenRunId)) return null;

        return read(client.fetchHistory(WORKFLOW_ID, runId(description)).getEvents(),
                running ? description.getPendingActivitiesList() : List.of());
    }

    private Optional<DescribeWorkflowExecutionResponse> describe() {
        try {
            return Optional.of(client.newUntypedWorkflowStub(WORKFLOW_ID).describe().getRawDescription());
        } catch (WorkflowNotFoundException e) {
            return Optional.empty();
        }
    }

    private static String runId(DescribeWorkflowExecutionResponse description) {
        return description.getWorkflowExecutionInfo().getExecution().getRunId();
    }

    // Goes through everything Temporal wrote down about the transfer, in order, to see how far it got.
    private static Transfer read(List<HistoryEvent> history, List<PendingActivityInfo> pendingActivities) {
        SendMoneyWorkflowInput input = null;
        String status = "confirming";
        Long confirmBy = null;
        int attempt = 0;
        String lastError = null;
        Map<Long, String> activityNames = new HashMap<>(); // by the ID of the event that scheduled it

        for (HistoryEvent event : history) {
            switch (event.getEventType()) {
                case EVENT_TYPE_WORKFLOW_EXECUTION_STARTED -> input = decode(
                        event.getWorkflowExecutionStartedEventAttributes().getInput(), SendMoneyWorkflowInput.class);

                // The first timer is the time to confirm. The second is the money being on its way.
                case EVENT_TYPE_TIMER_STARTED -> {
                    if (status.equals("confirming")) {
                        confirmBy = millis(event.getEventTime())
                                + event.getTimerStartedEventAttributes().getStartToFireTimeout().getSeconds() * 1000
                                + event.getTimerStartedEventAttributes().getStartToFireTimeout().getNanos() / 1_000_000;
                    }
                }
                case EVENT_TYPE_TIMER_FIRED -> {
                    if (status.equals("confirming")) status = "expiring";
                }

                // Only the first answer counts, like in the workflow.
                case EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED -> {
                    if (status.equals("confirming")) {
                        boolean yes = event.getWorkflowExecutionSignaledEventAttributes().getSignalName().equals("confirm");
                        status = yes ? "withdrawing" : "cancelling";
                    }
                }

                case EVENT_TYPE_ACTIVITY_TASK_SCHEDULED -> {
                    String name = event.getActivityTaskScheduledEventAttributes().getActivityType().getName();
                    activityNames.put(event.getEventId(), name);
                    // A refund stays "refunding" until it's over: giving the money back, and saying so.
                    if (!status.equals("refunding")) {
                        status = switch (name) {
                            case "Withdraw" -> "withdrawing";
                            case "Deposit" -> "depositing";
                            default -> "notifying";
                        };
                    }
                }
                case EVENT_TYPE_ACTIVITY_TASK_COMPLETED -> {
                    String name = activityNames.get(event.getActivityTaskCompletedEventAttributes().getScheduledEventId());
                    if (!status.equals("refunding")) status = name.equals("Withdraw") ? "on-its-way" : "notifying";
                }
                case EVENT_TYPE_ACTIVITY_TASK_FAILED -> {
                    String name = activityNames.get(event.getActivityTaskFailedEventAttributes().getScheduledEventId());
                    if (name.equals("Deposit")) status = "refunding";
                }

                case EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED -> status = decode(
                        event.getWorkflowExecutionCompletedEventAttributes().getResult(), SendMoneyWorkflowOutput.class)
                        .status();
                case EVENT_TYPE_WORKFLOW_EXECUTION_FAILED -> {
                    status = "failed";
                    lastError = reason(event.getWorkflowExecutionFailedEventAttributes().getFailure());
                }
                case EVENT_TYPE_WORKFLOW_EXECUTION_TERMINATED,
                     EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED,
                     EVENT_TYPE_WORKFLOW_EXECUTION_TIMED_OUT -> status = "failed";
                default -> {}
            }
        }

        // A bank call that's being retried isn't in the history until it's over, so this comes separately.
        for (PendingActivityInfo activity : pendingActivities) {
            attempt = activity.getAttempt();
            if (activity.hasLastFailure()) lastError = reason(activity.getLastFailure());
        }

        return new Transfer(input.from(), input.to(), input.amount(), status,
                status.equals("confirming") ? confirmBy : null, attempt, lastError);
    }

    // What went wrong in the first place. Temporal wraps it in other failures on the way.
    private static String reason(Failure failure) {
        while (failure.hasCause()) failure = failure.getCause();
        return failure.getMessage().isEmpty() ? "The bank can't be reached" : failure.getMessage();
    }

    private static <T> T decode(Payloads payloads, Class<T> type) {
        return DefaultDataConverter.STANDARD_INSTANCE.fromPayloads(0, Optional.of(payloads), type, type);
    }

    private static long millis(com.google.protobuf.Timestamp time) {
        return time.getSeconds() * 1000 + time.getNanos() / 1_000_000;
    }
}
