package sendmoney.model;

public class ActivitiesInput {
    public record WithdrawActivityInput(
        String name,
        String id,
        int amount
    ) {}

    public record DepositActivityInput(
        String name,
        String id,
        int amount
    ) {}

    public record AddNotificationActivityInput(
        String name,
        String id,
        String message
    ) {}
}

