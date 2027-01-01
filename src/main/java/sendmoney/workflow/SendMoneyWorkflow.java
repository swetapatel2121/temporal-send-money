package sendmoney.workflow;

import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import sendmoney.model.SendMoneyWorkflowInput;
import sendmoney.model.SendMoneyWorkflowOutput;

@WorkflowInterface
public interface SendMoneyWorkflow {
    @WorkflowMethod
    SendMoneyWorkflowOutput run(SendMoneyWorkflowInput input);

    @SignalMethod
    void confirm();

    @SignalMethod
    void cancel();
}
