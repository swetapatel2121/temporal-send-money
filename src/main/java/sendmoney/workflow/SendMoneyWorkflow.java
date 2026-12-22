package sendmoney.workflow;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

@WorkflowInterface
public interface SendMoneyWorkflow {
    @WorkflowMethod
    SendMoneyWorkflowOutput run(SendMoneyWorkflowInput input);
}
