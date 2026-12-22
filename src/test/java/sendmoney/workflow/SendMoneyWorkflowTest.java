package sendmoney.workflow;

import io.temporal.testing.TestWorkflowExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertNull;

public class SendMoneyWorkflowTest {

    @RegisterExtension
    public static final TestWorkflowExtension testWorkflowExtension =
            TestWorkflowExtension.newBuilder()
                    .setWorkflowTypes(SendMoneyWorkflowImpl.class)
                    .build();

    @Test
    public void emptyWorkflowRuns(SendMoneyWorkflow workflow) {
        SendMoneyWorkflowOutput output = workflow.run(new SendMoneyWorkflowInput());

        assertNull(output);
    }
}
