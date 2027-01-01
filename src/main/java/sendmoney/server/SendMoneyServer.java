package sendmoney.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.StatusRuntimeException;
import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowServiceException;
import io.temporal.serviceclient.RpcRetryOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;

import java.lang.ProcessBuilder.Redirect;
import java.time.Duration;
import java.util.Map;

// Serves the page and its HTTP API. It also runs the worker, as a separate program that it can crash.
public class SendMoneyServer {
    // Everything the page shows.
    record State(JsonNode accounts, String worker, Transfer transfer) {}

    public static void main(String[] args) throws Exception {
        String temporalAddress = System.getenv().getOrDefault("TEMPORAL_ADDRESS", "127.0.0.1:7233");
        String bankUrl = System.getenv().getOrDefault("BANK_URL", "http://localhost:7081");

        WorkflowServiceStubs temporal = WorkflowServiceStubs.newServiceStubs(WorkflowServiceStubsOptions.newBuilder()
                .setTarget(temporalAddress)
                // If Temporal isn't running, say so after 2 seconds instead of a minute.
                .setRpcRetryOptions(RpcRetryOptions.newBuilder().setExpiration(Duration.ofSeconds(2)).build())
                .build());
        Transfers transfers = new Transfers(WorkflowClient.newInstance(temporal),
                Duration.ofSeconds(5).toMillis(), Duration.ofMinutes(2).toMillis());
        WorkerProcess worker = new WorkerProcess(temporalAddress, bankUrl, Redirect.INHERIT);

        createApp(transfers, new BankClient(bankUrl), worker).start("localhost", 7080);
        worker.start();
    }

    // Sets up the routes without starting the server, so tests can run it on a free port.
    static Javalin createApp(Transfers transfers, BankClient bank, WorkerProcess worker) {
        // Also serves the web page from the web/ folder. It's read from disk, so changes show up on reload.
        Javalin app = Javalin.create(config -> config.staticFiles.add("web", Location.EXTERNAL));

        app.get("/api/state", ctx -> ctx.json(state(transfers, bank, worker)));

        app.post("/api/transfer", ctx -> {
            JsonNode body = ctx.bodyAsClass(JsonNode.class);
            String from = body.path("from").asText();
            String to = body.path("to").asText();
            JsonNode amount = body.path("amount");
            // Checked here because putting the body straight into a record would turn 50.5 into 50.
            if (!amount.isInt() || amount.asInt() <= 0) {
                throw new ApiException(400, "The amount has to be a whole number above zero");
            }
            for (String name : new String[] {from, to}) {
                if (!bank.hasAccount(name)) throw new ApiException(400, "There's no account called \"" + name + "\"");
            }
            if (from.equals(to)) throw new ApiException(400, "The money has to go to someone else");

            transfers.start(from, to, amount.asInt());
            ctx.status(201).json(state(transfers, bank, worker));
        });

        app.post("/api/transfer/confirm", ctx -> {
            transfers.confirm();
            ctx.status(202);
        });

        app.post("/api/transfer/cancel", ctx -> {
            transfers.cancel();
            ctx.status(202);
        });

        app.post("/api/worker/crash", ctx -> {
            worker.crash();
            ctx.status(202);
        });

        app.post("/api/worker/start", ctx -> {
            worker.start();
            ctx.status(202);
        });

        app.put("/api/accounts/{name}/status", ctx -> {
            bank.setStatus(ctx.pathParam("name"), ctx.bodyAsClass(JsonNode.class).path("status").asText());
            ctx.json(state(transfers, bank, worker));
        });

        app.post("/api/reset", ctx -> {
            transfers.reset(); // first, so the old transfer can't move money in the fresh accounts
            bank.reset();
            ctx.json(state(transfers, bank, worker));
        });

        app.exception(ApiException.class, (e, ctx) ->
                ctx.status(e.status).json(Map.of("error", e.getMessage())));
        app.exception(JsonProcessingException.class, (e, ctx) ->
                ctx.status(400).json(Map.of("error", "The request body isn't valid JSON")));
        // Temporal's client throws either of these when it can't reach the Temporal server.
        app.exception(StatusRuntimeException.class, (e, ctx) ->
                ctx.status(503).json(Map.of("error", "Temporal isn't answering. Start it with: make temporal")));
        app.exception(WorkflowServiceException.class, (e, ctx) ->
                ctx.status(503).json(Map.of("error", "Temporal isn't answering. Start it with: make temporal")));

        return app;
    }

    private static State state(Transfers transfers, BankClient bank, WorkerProcess worker) {
        return new State(bank.accounts(), worker.isRunning() ? "running" : "crashed", transfers.current());
    }
}
