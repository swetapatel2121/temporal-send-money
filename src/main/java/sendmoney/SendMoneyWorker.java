package sendmoney;

import io.temporal.client.WorkflowClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import sendmoney.workflow.SendMoneyActivitiesImpl;
import sendmoney.workflow.SendMoneyWorkflowImpl;

public class SendMoneyWorker {
    public static final String TASK_QUEUE = "send-money";

    public static void main(String[] args) {
        String temporalAddress = System.getenv().getOrDefault("TEMPORAL_ADDRESS", "127.0.0.1:7233");
        String bankUrl = System.getenv().getOrDefault("BANK_URL", "http://localhost:7081");

        // If the server started this worker, stop when the server does. A worker left behind would keep
        // making transfers, and the next server's crash button couldn't reach it.
        if (System.getenv("STARTED_BY_SERVER") != null) {
            ProcessHandle.current().parent().ifPresent(server ->
                    server.onExit().thenRun(() -> Runtime.getRuntime().halt(0)));
        }

        WorkflowServiceStubs service = WorkflowServiceStubs.newServiceStubs(
                WorkflowServiceStubsOptions.newBuilder().setTarget(temporalAddress).build());
        WorkflowClient client = WorkflowClient.newInstance(service);
        WorkerFactory factory = WorkerFactory.newInstance(client);

        Worker worker = factory.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(SendMoneyWorkflowImpl.class);
        worker.registerActivitiesImplementations(new SendMoneyActivitiesImpl(bankUrl));
        factory.start();
    }
}
