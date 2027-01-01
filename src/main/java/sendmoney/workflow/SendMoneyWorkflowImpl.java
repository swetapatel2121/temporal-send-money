package sendmoney.workflow;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;
import sendmoney.model.ActivitiesInput;
import sendmoney.model.SendMoneyWorkflowInput;
import sendmoney.model.SendMoneyWorkflowOutput;

import java.time.Duration;

public class SendMoneyWorkflowImpl implements SendMoneyWorkflow{
    private final ActivityOptions options =
            ActivityOptions.newBuilder()
                    .setStartToCloseTimeout(Duration.ofSeconds(5))
                    .setRetryOptions(RetryOptions.newBuilder().setMaximumInterval(Duration.ofSeconds(2)).build()) // we want the workflow to keep trying if the bank is down
                    .build();

    private final SendMoneyActivities activities =
            Workflow.newActivityStub(SendMoneyActivities.class, options);

    @Override
    public SendMoneyWorkflowOutput run(SendMoneyWorkflowInput input) {
        String withdrawId = Workflow.getInfo().getRunId() + "-withdraw";
        activities.withdraw(new ActivitiesInput.WithdrawActivityInput(input.from(), withdrawId, input.amount()));

        Workflow.sleep(input.onItsWayMs());

        String depositId = Workflow.getInfo().getRunId() + "-deposit";
        activities.deposit(new ActivitiesInput.DepositActivityInput(input.to(), depositId, input.amount()));

        String notificationIdFrom = Workflow.getInfo().getRunId() + "-notification-" + input.from();
        String notificationMessage = input.from() + " sent " + input.amount() + " to " + input.to();
        activities.addNotification(
                new ActivitiesInput.AddNotificationActivityInput(input.from(), notificationIdFrom, notificationMessage)
        );

        String notificationIdTo = Workflow.getInfo().getRunId() + "-notification-" + input.to();
        activities.addNotification(
                new ActivitiesInput.AddNotificationActivityInput(input.to(), notificationIdTo, notificationMessage)
        );
        return new SendMoneyWorkflowOutput("Done");
    }
}
