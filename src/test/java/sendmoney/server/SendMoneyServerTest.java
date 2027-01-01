package sendmoney.server;

import io.javalin.Javalin;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import sendmoney.bank.Bank;
import sendmoney.bank.FakeBank;
import sendmoney.model.SendMoneyWorkflowOutput;
import sendmoney.workflow.SendMoneyActivitiesImpl;
import sendmoney.workflow.SendMoneyWorkflowImpl;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Calls the page's API over HTTP. Temporal is the in-memory test version, so the waits take no real time. The worker
// runs inside the test, and a mock stands in for the program that the crash button kills.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SendMoneyServerTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String SEND_50 = "{\"from\":\"Sweta\",\"to\":\"Sam\",\"amount\":50}";

    private final TestWorkflowEnvironment temporal = TestWorkflowEnvironment.newInstance();
    private final Bank bank = new Bank();
    private final WorkerProcess workerProcess = mock(WorkerProcess.class);
    private Javalin bankServer;
    private Javalin app;

    @BeforeEach
    void start() {
        bankServer = FakeBank.createApp(bank).start(0);
        Worker worker = temporal.newWorker("send-money");
        worker.registerWorkflowImplementationTypes(SendMoneyWorkflowImpl.class);
        worker.registerActivitiesImplementations(new SendMoneyActivitiesImpl("http://localhost:" + bankServer.port()));
        temporal.start();
        app = SendMoneyServer.createApp(temporal.getWorkflowClient(), bank, workerProcess).start(0);
    }

    @AfterEach
    void stop() {
        app.stop();
        temporal.close();
        bankServer.stop();
    }

    @Test
    void showsTheAccountsAndWhetherTheWorkerIsRunning() throws Exception {
        when(workerProcess.isRunning()).thenReturn(true);

        assertEquals("""
                {"accounts":[\
                {"name":"Sweta","balance":500,"status":"open","notifications":[]},\
                {"name":"Sam","balance":500,"status":"open","notifications":[]}],\
                "workerRunning":true}""", send("GET", "/api/state", "").body());
    }

    @Test
    void confirmedMoneyArrives() throws Exception {
        assertEquals(200, send("POST", "/api/transfer", SEND_50).statusCode());
        assertEquals(200, send("POST", "/api/transfer/confirm", "").statusCode());

        assertEquals("arrived", transferResult());
        assertEquals(450, bank.accounts().get(0).getBalance());
        assertEquals(550, bank.accounts().get(1).getBalance());
    }

    @Test
    void cancellingMovesNothing() throws Exception {
        send("POST", "/api/transfer", SEND_50);
        assertEquals(200, send("POST", "/api/transfer/cancel", "").statusCode());

        assertEquals("cancelled", transferResult());
        assertEquals(500, bank.accounts().get(0).getBalance());
    }

    @Test
    void theMoneyComesBackIfSamsAccountIsClosed() throws Exception {
        assertEquals(200, send("PUT", "/api/accounts/Sam/status", "{\"status\":\"closed\"}").statusCode());
        send("POST", "/api/transfer", SEND_50);
        send("POST", "/api/transfer/confirm", "");

        assertEquals("refunded", transferResult());
        assertEquals(500, bank.accounts().get(0).getBalance());
    }

    @Test
    void anAnswerAfterTheTwoMinutesIsTooLate() throws Exception {
        send("POST", "/api/transfer", SEND_50);

        assertEquals("expired", transferResult());
        assertEquals(409, send("POST", "/api/transfer/confirm", "").statusCode());
    }

    @Test
    void refusesABadAmountAndASecondTransfer() throws Exception {
        assertEquals(400, send("POST", "/api/transfer", "{\"from\":\"Sweta\",\"to\":\"Sam\",\"amount\":0}").statusCode());

        assertEquals(200, send("POST", "/api/transfer", SEND_50).statusCode());
        HttpResponse<String> second = send("POST", "/api/transfer", SEND_50);
        assertEquals(409, second.statusCode());
        assertEquals("There's already a transfer going on. Start over to stop it.", second.body());
    }

    @Test
    void startingOverStopsTheTransfer() throws Exception {
        send("POST", "/api/transfer", SEND_50);
        send("POST", "/api/transfer/confirm", "");
        while (bank.accounts().get(0).getBalance() == 500) Thread.sleep(10); // until the money is on its way

        assertEquals(200, send("POST", "/api/reset", "").statusCode());
        temporal.sleep(Duration.ofSeconds(10)); // it would have arrived by now
        assertEquals(500, bank.accounts().get(0).getBalance());
        assertEquals(500, bank.accounts().get(1).getBalance());
    }

    @Test
    void crashesAndStartsTheWorker() throws Exception {
        send("POST", "/api/worker/crash", "");
        verify(workerProcess).crash();

        send("POST", "/api/worker/start", "");
        verify(workerProcess).start();
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    // Waits until the transfer is over. Temporal's test version skips the waiting.
    private String transferResult() {
        return temporal.getWorkflowClient().newUntypedWorkflowStub("send-money")
                .getResult(SendMoneyWorkflowOutput.class).status();
    }
}
