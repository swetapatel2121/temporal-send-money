package sendmoney.workflow;

import io.temporal.activity.ActivityInterface;
import sendmoney.model.ActivitiesInput;

@ActivityInterface
public interface SendMoneyActivities{
    void withdraw(ActivitiesInput.WithdrawActivityInput withdrawActivityInput);
    void deposit(ActivitiesInput.DepositActivityInput depositActivityInput);
    void addNotification(ActivitiesInput.AddNotificationActivityInput addNotificationActivityInput);
}
