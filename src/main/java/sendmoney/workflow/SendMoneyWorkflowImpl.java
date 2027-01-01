package sendmoney.workflow;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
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

    private Boolean confirmed;

    @Override
    public SendMoneyWorkflowOutput run(SendMoneyWorkflowInput input) {
        Workflow.await(Duration.ofMillis(input.confirmMs()), () -> confirmed != null);
        // Check the answer, not what await returns. If the worker was dead for a while, await can say the time ran out
        // even though the answer came in time.
        if (confirmed == null) {
            return new SendMoneyWorkflowOutput("expired");
        }
        if (!confirmed) {
            return new SendMoneyWorkflowOutput("cancelled");
        }

        try {
            String withdrawId = Workflow.getInfo().getRunId() + "-withdraw";
            activities.withdraw(new ActivitiesInput.WithdrawActivityInput(input.from(), withdrawId, input.amount()));
        } catch (ActivityFailure refused) {
            return new SendMoneyWorkflowOutput("not-enough-money");
        }

        Workflow.sleep(input.onItsWayMs());

        try {
            String depositId = Workflow.getInfo().getRunId() + "-deposit";
            activities.deposit(new ActivitiesInput.DepositActivityInput(input.to(), depositId, input.amount()));
        } catch (ActivityFailure refused) {
            String depositId = Workflow.getInfo().getRunId() + "-deposit-refunded";
            activities.deposit(new ActivitiesInput.DepositActivityInput(input.from(), depositId, input.amount()));

            String notificationId = Workflow.getInfo().getRunId() + "-notification-refund";
            String message = input.to() + "'s bank refused the money, so you got your " + input.amount() + " back";
            activities.addNotification(
                    new ActivitiesInput.AddNotificationActivityInput(input.from(), notificationId, message)
            );
            return new SendMoneyWorkflowOutput("refunded");
        }


        String notificationIdFrom = Workflow.getInfo().getRunId() + "-notification-" + input.from();
        String notificationMessage = input.from() + " sent " + input.amount() + " to " + input.to();
        activities.addNotification(
                new ActivitiesInput.AddNotificationActivityInput(input.from(), notificationIdFrom, notificationMessage)
        );

        String notificationIdTo = Workflow.getInfo().getRunId() + "-notification-" + input.to();
        activities.addNotification(
                new ActivitiesInput.AddNotificationActivityInput(input.to(), notificationIdTo, notificationMessage)
        );
        return new SendMoneyWorkflowOutput("arrived");
    }

    @Override
    public void confirm() {
        if (confirmed == null) {
            confirmed = true;
        }
    }

    @Override
    public void cancel() {
        if (confirmed == null) {
            confirmed = false;
        }
    }
}
