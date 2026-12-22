package sendmoney.model;

import java.util.ArrayList;
import java.util.List;

public class Account {
    private final String name;
    private int balance;
    private String status; // "open", "down" (its bank isn't answering) or "closed"
    private final List<String> notifications;

    public Account(String name, int balance) {
        this(name, balance, "open", List.of());
    }

    private Account(String name, int balance, String status, List<String> notifications) {
        this.name = name;
        this.balance = balance;
        this.status = status;
        this.notifications = new ArrayList<>(notifications);
    }

    public String getName() { return name; }
    public int getBalance() { return balance; }
    public String getStatus() { return status; }
    public List<String> getNotifications() { return notifications; }

    public void withdraw(int amount) { balance -= amount; }
    public void deposit(int amount) { balance += amount; }
    public void setStatus(String status) { this.status = status; }
    public void addNotification(String message) { notifications.add(message); }

    // A snapshot to send back. The real account could change while it's being turned into JSON.
    public Account copy() { return new Account(name, balance, status, notifications); }
}
