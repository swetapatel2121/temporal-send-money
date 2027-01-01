package sendmoney;

import io.temporal.client.WorkflowClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import sendmoney.workflow.SendMoneyActivitiesImpl;
import sendmoney.workflow.SendMoneyWorkflowImpl;

public class SendMoneyWorker {
    public static void main(String[] args) {
        WorkflowServiceStubs service = WorkflowServiceStubs.newLocalServiceStubs();
        WorkflowClient client = WorkflowClient.newInstance(service);
        WorkerFactory factory = WorkerFactory.newInstance(client);

        Worker worker = factory.newWorker("send-money");
        worker.registerWorkflowImplementationTypes(SendMoneyWorkflowImpl.class);
        worker.registerActivitiesImplementations(new SendMoneyActivitiesImpl("http://localhost:7081"));
        factory.start();

    }
}
