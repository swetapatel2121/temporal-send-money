package sendmoney.bank;

import sendmoney.model.Account;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// The fake bank's accounts and rules. It's all in memory, so restarting the bank starts over.
// The methods are synchronized because the web server handles several requests at the same time.
public class Bank {
    private static final int STARTING_BALANCE = 500;
    private static final Set<String> STATUSES = Set.of("open", "down", "closed");

    private final Map<String, Account> accounts = new LinkedHashMap<>();
    private final Set<String> finishedIds = new HashSet<>();

    public Bank() {
        reset();
    }

    public synchronized List<Account> reset() {
        for (String name : List.of("Sweta", "Sam")) {
            accounts.put(name, new Account(name, STARTING_BALANCE));
        }
        finishedIds.clear();
        return accounts();
    }

    public synchronized List<Account> accounts() {
        return accounts.values().stream().map(Account::copy).toList();
    }

    public synchronized Account setStatus(String name, String status) {
        if (status == null || !STATUSES.contains(status)) {
            throw new BankException(400, "The status can be open, down or closed");
        }
        Account account = find(name);
        account.setStatus(status);
        return account.copy();
    }

    synchronized Account withdraw(String name, String id, int amount) {
        Account account = find(name);
        return moveMoney(account, id, amount, () -> {
            if (account.getBalance() < amount) throw new BankException(409, "Not enough money");
            account.withdraw(amount);
        });
    }

    synchronized Account deposit(String name, String id, int amount) {
        Account account = find(name);
        return moveMoney(account, id, amount, () -> account.deposit(amount));
    }

    // Notifications go to the person's phone, so they arrive whatever the account's status is.
    synchronized Account addNotification(String name, String id, String message) {
        if (message == null || message.isBlank()) throw new BankException(400, "The message is missing");
        Account account = find(name);
        return once(account, id, () -> account.addNotification(message));
    }

    private Account find(String name) {
        Account account = accounts.get(name);
        if (account == null) throw new BankException(404, "There's no account called " + name);
        return account;
    }

    private Account moveMoney(Account account, String id, int amount, Runnable move) {
        if (amount <= 0) throw new BankException(400, "The amount has to be above zero");
        if (account.getStatus().equals("down")) {
            throw new BankException(503, account.getName() + "'s bank is down");
        }
        return once(account, id, () -> {
            // Checked only for a new ID. If the money already arrived, asking again must still say so,
            // or it would be refunded too.
            if (account.getStatus().equals("closed")) {
                throw new BankException(409, account.getName() + "'s account is closed");
            }
            move.run();
        });
    }

    // Makes the change only if this ID hasn't been handled before. The ID is saved only once the change
    // worked, so a request that failed can be sent again.
    private Account once(Account account, String id, Runnable change) {
        if (id == null || id.isBlank()) throw new BankException(400, "The ID is missing");
        if (!finishedIds.contains(id)) {
            change.run();
            finishedIds.add(id);
        }
        return account.copy();
    }
}
