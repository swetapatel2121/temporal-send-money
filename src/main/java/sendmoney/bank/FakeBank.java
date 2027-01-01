package sendmoney.bank;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.javalin.Javalin;

import java.util.Map;

// The fake bank's HTTP API. No real money is involved. The rules are in Bank.
public class FakeBank {
    record Transaction(String id, int amount) {}
    record Notification(String id, String message) {}
    record StatusChange(String status) {}

    public static void main(String[] args) {
        createApp().start(7081);
    }

    // Sets up a new bank without starting it, so each test can have its own.
    public static Javalin createApp() {
        Bank bank = new Bank();
        Javalin app = Javalin.create();

        app.get("/accounts", ctx -> ctx.json(bank.accounts()));

        app.post("/accounts/{name}/withdraw", ctx -> {
            Transaction transaction = ctx.bodyAsClass(Transaction.class);
            ctx.json(bank.withdraw(ctx.pathParam("name"), transaction.id(), transaction.amount()));
        });

        app.post("/accounts/{name}/deposit", ctx -> {
            Transaction transaction = ctx.bodyAsClass(Transaction.class);
            ctx.json(bank.deposit(ctx.pathParam("name"), transaction.id(), transaction.amount()));
        });

        app.post("/accounts/{name}/notifications", ctx -> {
            Notification notification = ctx.bodyAsClass(Notification.class);
            ctx.json(bank.addNotification(ctx.pathParam("name"), notification.id(), notification.message()));
        });

        app.put("/accounts/{name}/status", ctx -> {
            StatusChange change = ctx.bodyAsClass(StatusChange.class);
            ctx.json(bank.setStatus(ctx.pathParam("name"), change.status()));
        });

        app.post("/reset", ctx -> ctx.json(bank.reset()));

        app.exception(BankException.class, (e, ctx) ->
                ctx.status(e.status).json(Map.of("error", e.getMessage())));
        app.exception(JsonProcessingException.class, (e, ctx) ->
                ctx.status(400).json(Map.of("error", "The request body isn't valid")));

        return app;
    }
}
