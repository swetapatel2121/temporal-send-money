package sendmoney.model;

public record SendMoneyWorkflowInput (
    String from,
    String to,
    int amount,
    long onItsWayMs,
    long confirmMs
) {}
