package sendmoney.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.temporal.client.WorkflowClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import sendmoney.bank.FakeBank;

import java.io.File;
import java.lang.ProcessBuilder.Redirect;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

// Calls the page's API over HTTP, with nothing faked but the bank: a throwaway Temporal server, and a real worker
// that really gets killed. The money is only on its way for a second here, instead of 5.
@Timeout(value = 40, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SendMoneyServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String SEND_50 = "{\"from\":\"Sweta\",\"to\":\"Sam\",\"amount\":50}";

    private static TemporalDevServer temporal;
    private static Javalin bank;
    private static WorkerProcess worker;
    private static Javalin app;
    private static Javalin impatientApp; // gives you only half a second to confirm

    @BeforeAll
    static void startEverything() throws Exception {
        bank = FakeBank.createApp().start(0);
        String bankUrl = "http://localhost:" + bank.port();
        temporal = TemporalDevServer.start();
        worker = new WorkerProcess(temporal.address(), bankUrl, Redirect.appendTo(new File("target", "worker.log")));

        WorkflowClient client = WorkflowClient.newInstance(temporal.service());
        app = SendMoneyServer.createApp(new Transfers(client, 1000, 60_000), new BankClient(bankUrl), worker).start(0);
        impatientApp = SendMoneyServer.createApp(new Transfers(client, 1000, 500), new BankClient(bankUrl), worker).start(0);
    }

    @AfterAll
    static void stopEverything() throws Exception {
        if (worker != null) worker.crash();
        if (temporal != null) temporal.close();
        if (app != null) app.stop();
        if (impatientApp != null) impatientApp.stop();
        if (bank != null) bank.stop();
    }

    @BeforeEach
    void startOver() throws Exception {
        assertEquals(202, send(app, "POST", "/api/worker/start", "").statusCode());
        assertEquals(200, send(app, "POST", "/api/reset", "").statusCode());
    }

    @Test
    void startsWith500EachAndNoTransfer() throws Exception {
        JsonNode state = state(app);

        assertEquals("""
                [{"name":"Sweta","balance":500,"status":"open","notifications":[]},\
                {"name":"Sam","balance":500,"status":"open","notifications":[]}]""", state.get("accounts").toString());
        assertEquals("running", state.get("worker").asText());
        assertTrue(state.get("transfer").isNull());
    }

    @Test
    void confirmedMoneyArrives() throws Exception {
        long before = System.currentTimeMillis();
        HttpResponse<String> sent = send(app, "POST", "/api/transfer", SEND_50);

        assertEquals(201, sent.statusCode(), sent.body());
        JsonNode transfer = JSON.readTree(sent.body()).get("transfer");
        assertEquals("Sweta", transfer.get("from").asText());
        assertEquals("Sam", transfer.get("to").asText());
        assertEquals(50, transfer.get("amount").asInt());
        assertEquals("confirming", transfer.get("status").asText());

        // The minute to confirm starts once the worker has asked.
        waitUntil(() -> !state(app).get("transfer").get("confirmBy").isNull(), "a time to confirm by");
        long confirmBy = state(app).get("transfer").get("confirmBy").asLong();
        assertTrue(confirmBy >= before + 60_000 && confirmBy <= System.currentTimeMillis() + 60_000, "confirmBy " + confirmBy);
        assertBalances(500, 500);

        assertEquals(202, send(app, "POST", "/api/transfer/confirm", "").statusCode());
        waitForStatus(app, "on-its-way");
        assertBalances(450, 500);
        assertTrue(state(app).get("transfer").get("confirmBy").isNull());

        waitForStatus(app, "arrived");
        assertBalances(450, 550);
        assertEquals("[\"Sweta sent 50 to Sam\"]", state(app).get("accounts").get(1).get("notifications").toString());
    }

    @Test
    void itWorksInTheOtherDirectionToo() throws Exception {
        send(app, "POST", "/api/transfer", "{\"from\":\"Sam\",\"to\":\"Sweta\",\"amount\":20}");
        send(app, "POST", "/api/transfer/confirm", "");

        waitForStatus(app, "arrived");
        assertBalances(520, 480);
    }

    // ---- crashing the worker ----

    @Test
    void aTransferSurvivesACrashWhileTheMoneyIsOnItsWay() throws Exception {
        send(app, "POST", "/api/transfer", SEND_50);
        send(app, "POST", "/api/transfer/confirm", "");
        waitForStatus(app, "on-its-way");

        assertEquals(202, send(app, "POST", "/api/worker/crash", "").statusCode());
        assertEquals("crashed", state(app).get("worker").asText());

        // Much longer than the second it should take. The money has left, and nobody is there to deliver it.
        Thread.sleep(3000);
        assertEquals("on-its-way", state(app).get("transfer").get("status").asText());
        assertBalances(450, 500);

        assertEquals(202, send(app, "POST", "/api/worker/start", "").statusCode());
        assertEquals("running", state(app).get("worker").asText());
        waitForStatus(app, "arrived");
        assertBalances(450, 550);
    }

    @Test
    void youCanSendAndConfirmWhileTheWorkerIsDead() throws Exception {
        send(app, "POST", "/api/worker/crash", "");

        assertEquals(201, send(app, "POST", "/api/transfer", SEND_50).statusCode());
        assertEquals("confirming", state(app).get("transfer").get("status").asText());
        assertEquals(202, send(app, "POST", "/api/transfer/confirm", "").statusCode());
        assertEquals("withdrawing", state(app).get("transfer").get("status").asText());
        assertBalances(500, 500);

        send(app, "POST", "/api/worker/start", "");
        waitForStatus(app, "arrived");
        assertBalances(450, 550);
    }

    // ---- "Is this you?" ----

    @Test
    void cancellingMovesNothing() throws Exception {
        send(app, "POST", "/api/transfer", SEND_50);
        assertEquals(202, send(app, "POST", "/api/transfer/cancel", "").statusCode());

        waitForStatus(app, "cancelled");
        assertBalances(500, 500);
    }

    @Test
    void withoutAnAnswerItExpires() throws Exception {
        send(impatientApp, "POST", "/api/transfer", SEND_50);

        waitForStatus(impatientApp, "expired");
        assertBalances(500, 500);
    }

    @Test
    void anAnswerAfterTheTimeIsUpIsRefused() throws Exception {
        send(impatientApp, "POST", "/api/transfer", SEND_50);
        waitUntil(() -> !state(impatientApp).get("transfer").get("confirmBy").isNull(), "a time to confirm by");
        send(impatientApp, "POST", "/api/worker/crash", "");

        // Nobody is there to end the transfer, but the time is up.
        waitForStatus(impatientApp, "expiring");
        assertRefused(409, send(impatientApp, "POST", "/api/transfer/confirm", ""));

        send(impatientApp, "POST", "/api/worker/start", "");
        waitForStatus(impatientApp, "expired");
        assertBalances(500, 500);
    }

    @Test
    void anAnswerNobodyAskedForIsRefused() throws Exception {
        assertRefused(409, send(app, "POST", "/api/transfer/confirm", ""));
        assertRefused(409, send(app, "POST", "/api/transfer/cancel", ""));
    }

    // ---- when the bank can't or won't ----

    @Test
    void itShowsTheTriesWhileABankIsDown() throws Exception {
        assertEquals(200, send(app, "PUT", "/api/accounts/Sam/status", "{\"status\":\"down\"}").statusCode());
        send(app, "POST", "/api/transfer", SEND_50);
        send(app, "POST", "/api/transfer/confirm", "");

        waitUntil(() -> state(app).get("transfer").get("attempt").asInt() >= 3, "a third try");
        JsonNode transfer = state(app).get("transfer");
        assertEquals("depositing", transfer.get("status").asText());
        assertEquals("Sam's bank is down", transfer.get("lastError").asText());
        assertBalances(450, 500);

        send(app, "PUT", "/api/accounts/Sam/status", "{\"status\":\"open\"}");
        waitForStatus(app, "arrived");
        assertEquals(0, state(app).get("transfer").get("attempt").asInt());
        assertTrue(state(app).get("transfer").get("lastError").isNull());
        assertBalances(450, 550);
    }

    @Test
    void aRefundShowsWhileItsGoingOnAndWhenItsDone() throws Exception {
        send(app, "PUT", "/api/accounts/Sam/status", "{\"status\":\"closed\"}");
        send(app, "POST", "/api/transfer", SEND_50);
        send(app, "POST", "/api/transfer/confirm", "");
        waitForStatus(app, "on-its-way");
        send(app, "PUT", "/api/accounts/Sweta/status", "{\"status\":\"down\"}"); // so the refund has to wait

        waitForStatus(app, "refunding");
        assertBalances(450, 500);

        send(app, "PUT", "/api/accounts/Sweta/status", "{\"status\":\"open\"}");
        waitForStatus(app, "refunded");
        assertBalances(500, 500);
    }

    @Test
    void tooMuchMoneyEndsTheTransfer() throws Exception {
        send(app, "POST", "/api/transfer", "{\"from\":\"Sweta\",\"to\":\"Sam\",\"amount\":501}");
        send(app, "POST", "/api/transfer/confirm", "");

        waitForStatus(app, "not-enough-money");
        assertBalances(500, 500);
    }

    // ---- requests that make no sense ----

    @Test
    void refusesASecondTransferUntilTheFirstIsOver() throws Exception {
        send(app, "POST", "/api/transfer", SEND_50);
        assertRefused(409, send(app, "POST", "/api/transfer", SEND_50));

        send(app, "POST", "/api/transfer/cancel", "");
        waitForStatus(app, "cancelled");
        assertEquals(201, send(app, "POST", "/api/transfer", SEND_50).statusCode());
    }

    @Test
    void refusesRequestsThatMakeNoSense() throws Exception {
        for (String amount : List.of("0", "-5", "50.5", "50.0", "\"50\"", "null", "99999999999")) {
            assertRefused(400, send(app, "POST", "/api/transfer", "{\"from\":\"Sweta\",\"to\":\"Sam\",\"amount\":" + amount + "}"));
        }
        assertRefused(400, send(app, "POST", "/api/transfer", "{\"from\":\"Sweta\",\"to\":\"Sweta\",\"amount\":50}"));
        assertRefused(400, send(app, "POST", "/api/transfer", "{\"from\":\"Sweta\",\"to\":\"Bob\",\"amount\":50}"));
        assertRefused(400, send(app, "POST", "/api/transfer", "{\"amount\":50}"));
        assertRefused(400, send(app, "POST", "/api/transfer", "not json"));
        assertRefused(400, send(app, "POST", "/api/transfer", ""));
        assertRefused(400, send(app, "PUT", "/api/accounts/Sam/status", "{\"status\":\"on holiday\"}"));
        assertRefused(404, send(app, "PUT", "/api/accounts/Bob%20Smith/status", "{\"status\":\"down\"}"));

        assertTrue(state(app).get("transfer").isNull());
    }

    // ---- starting over ----

    @Test
    void resetStopsTheTransferAndForgetsIt() throws Exception {
        send(app, "PUT", "/api/accounts/Sam/status", "{\"status\":\"down\"}");
        send(app, "POST", "/api/transfer", SEND_50);
        send(app, "POST", "/api/transfer/confirm", "");
        waitForStatus(app, "depositing");

        HttpResponse<String> reset = send(app, "POST", "/api/reset", "");
        assertEquals(200, reset.statusCode(), reset.body());
        assertTrue(JSON.readTree(reset.body()).get("transfer").isNull());

        Thread.sleep(2500); // longer than the wait between two tries
        assertBalances(500, 500);
        assertEquals(201, send(app, "POST", "/api/transfer", SEND_50).statusCode());
    }

    @Test
    void aRestartedServerShowsOnlyATransferThatsStillGoing() throws Exception {
        String bankUrl = "http://localhost:" + bank.port();
        WorkflowClient client = WorkflowClient.newInstance(temporal.service());

        send(app, "POST", "/api/transfer", SEND_50);
        Javalin restarted = SendMoneyServer.createApp(
                new Transfers(client, 1000, 60_000), new BankClient(bankUrl), worker).start(0);
        assertEquals("confirming", state(restarted).get("transfer").get("status").asText());
        restarted.stop();

        send(app, "POST", "/api/transfer/cancel", "");
        waitForStatus(app, "cancelled");
        restarted = SendMoneyServer.createApp(
                new Transfers(client, 1000, 60_000), new BankClient(bankUrl), worker).start(0);
        assertTrue(state(restarted).get("transfer").isNull());
        restarted.stop();
    }

    @Test
    void saysWhatIsntRunning() throws Exception {
        Javalin withoutABank = SendMoneyServer.createApp(
                new Transfers(WorkflowClient.newInstance(temporal.service()), 1000, 60_000),
                new BankClient("http://localhost:1"), worker).start(0);

        HttpResponse<String> response = send(withoutABank, "GET", "/api/state", "");
        withoutABank.stop();

        assertRefused(503, response);
        assertTrue(response.body().contains("make fake-bank"), response.body());
    }

    // ---- helpers ----

    private static HttpResponse<String> send(Javalin server, String method, String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build(), BodyHandlers.ofString());
    }

    private static JsonNode state(Javalin server) throws Exception {
        HttpResponse<String> response = send(server, "GET", "/api/state", "");
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private static void waitForStatus(Javalin server, String status) throws Exception {
        waitUntil(() -> state(server).get("transfer").get("status").asText().equals(status), "the status " + status);
    }

    private interface Check {
        boolean passes() throws Exception;
    }

    private static void waitUntil(Check check, String what) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (!check.passes()) {
            if (Instant.now().isAfter(deadline)) fail("Still waiting for " + what + ": " + state(app));
            Thread.sleep(50);
        }
    }

    private static void assertBalances(int sweta, int sam) throws Exception {
        JsonNode accounts = state(app).get("accounts");
        assertEquals(sweta, accounts.get(0).get("balance").asInt(), "Sweta's balance");
        assertEquals(sam, accounts.get(1).get("balance").asInt(), "Sam's balance");
    }

    private static void assertRefused(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertFalse(JSON.readTree(response.body()).get("error").asText().isBlank());
    }
}
