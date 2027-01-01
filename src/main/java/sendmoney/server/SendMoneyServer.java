package sendmoney.server;

import io.javalin.Javalin;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.staticfiles.Location;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import sendmoney.bank.Bank;
import sendmoney.bank.FakeBank;
import sendmoney.model.Account;
import sendmoney.model.SendMoneyWorkflowInput;
import sendmoney.workflow.SendMoneyWorkflow;

import java.time.Duration;
import java.util.List;

// Serves the page and its HTTP API, and runs the fake bank. It also starts the worker, as a separate program that
// it can crash. Nothing here needs the worker, so the page keeps working while it's dead.
public class SendMoneyServer {
    // There's one transfer at a time, always with this ID. Temporal refuses a second one while it's running.
    private static final String WORKFLOW_ID = "send-money";

    record TransferRequest(String from, String to, int amount) {}
    record StatusChange(String status) {}

    // Everything the page shows.
    record State(List<Account> accounts, boolean workerRunning) {}

    public static void main(String[] args) throws Exception {
        // Stops with an error if Temporal isn't running.
        WorkflowServiceStubs temporal = WorkflowServiceStubs.newConnectedServiceStubs(
                WorkflowServiceStubsOptions.getDefaultInstance(), Duration.ofSeconds(5));
        WorkflowClient client = WorkflowClient.newInstance(temporal);
        Bank bank = new Bank();
        WorkerProcess worker = new WorkerProcess();

        FakeBank.createApp(bank).start(7081);
        createApp(client, bank, worker).start("localhost", 7080);
        stopTransfer(client); // one from last time would move money in the new accounts
        worker.start();
        Runtime.getRuntime().addShutdownHook(new Thread(worker::crash)); // don't leave it behind
    }

    // Sets up the routes without starting the server, so tests can run it on a free port.
    static Javalin createApp(WorkflowClient client, Bank bank, WorkerProcess worker) {
        // Also serves the web page from the web/ folder. It's read from disk, so changes show up on reload.
        Javalin app = Javalin.create(config -> config.staticFiles.add("web", Location.EXTERNAL));

        app.get("/api/state", ctx -> ctx.json(new State(bank.accounts(), worker.isRunning())));

        app.post("/api/transfer", ctx -> {
            TransferRequest request = ctx.bodyAsClass(TransferRequest.class);
            if (request.amount() <= 0) throw new BadRequestResponse("The amount has to be above zero");

            SendMoneyWorkflow transfer = client.newWorkflowStub(SendMoneyWorkflow.class,
                    WorkflowOptions.newBuilder().setWorkflowId(WORKFLOW_ID).setTaskQueue("send-money").build());
            // The money is on its way for 5 seconds, and there are 2 minutes to confirm.
            WorkflowClient.start(transfer::run, new SendMoneyWorkflowInput(
                    request.from(), request.to(), request.amount(), 5_000, 120_000));
        });

        app.post("/api/transfer/confirm", ctx ->
                client.newWorkflowStub(SendMoneyWorkflow.class, WORKFLOW_ID).confirm());

        app.post("/api/transfer/cancel", ctx ->
                client.newWorkflowStub(SendMoneyWorkflow.class, WORKFLOW_ID).cancel());

        app.post("/api/worker/crash", ctx -> worker.crash());

        app.post("/api/worker/start", ctx -> worker.start());

        app.put("/api/accounts/{name}/status", ctx ->
                bank.setStatus(ctx.pathParam("name"), ctx.bodyAsClass(StatusChange.class).status()));

        app.post("/api/reset", ctx -> {
            stopTransfer(client); // first, so it can't move money in the new accounts
            bank.reset();
        });

        app.exception(WorkflowExecutionAlreadyStarted.class, (e, ctx) ->
                ctx.status(409).result("There's already a transfer going on. Start over to stop it."));
        app.exception(WorkflowNotFoundException.class, (e, ctx) ->
                ctx.status(409).result("That transfer is already over. Without an answer, it's cancelled after 2 minutes."));

        return app;
    }

    private static void stopTransfer(WorkflowClient client) {
        try {
            client.newUntypedWorkflowStub(WORKFLOW_ID).terminate("Start over");
        } catch (WorkflowNotFoundException e) {
            // There's nothing to stop.
        }
    }
}
