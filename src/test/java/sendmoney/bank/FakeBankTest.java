package sendmoney.bank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

// Calls the bank over HTTP, like the worker will. Each test gets a new bank on a free port.
@Timeout(15)
class FakeBankTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private Javalin app;

    @BeforeEach
    void startBank() {
        app = FakeBank.createApp().start(0);
    }

    @AfterEach
    void stopBank() {
        app.stop();
    }

    @Test
    void bothAccountsStartWith500() throws Exception {
        assertBalances(500, 500);
        assertEquals("open", account("Sweta").get("status").asText());
        assertEquals("open", account("Sam").get("status").asText());
    }

    @Test
    void withdrawAndDepositMoveTheMoney() throws Exception {
        HttpResponse<String> withdrawn = move("Sweta", "withdraw", "t1-withdraw", 50);
        assertEquals(200, withdrawn.statusCode());
        assertEquals(450, JSON.readTree(withdrawn.body()).get("balance").asInt());
        assertBalances(450, 500);

        assertEquals(200, move("Sam", "deposit", "t1-deposit", 50).statusCode());
        assertBalances(450, 550);
    }

    // ---- the same ID counts once ----

    @Test
    void askingAgainWithTheSameIdMovesTheMoneyOnce() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(200, move("Sweta", "withdraw", "t1-withdraw", 50).statusCode());
            assertEquals(200, move("Sam", "deposit", "t1-deposit", 50).statusCode());
        }

        assertBalances(450, 550);
    }

    @Test
    void theSameIdAtTheSameMomentMovesTheMoneyOnce() throws Exception {
        atTheSameTime(50, i -> moveRequest("Sweta", "withdraw", "t1-withdraw", 1));

        assertBalances(499, 500);
    }

    @Test
    void differentTransfersAtTheSameMomentAllCount() throws Exception {
        atTheSameTime(200, i -> moveRequest("Sweta", "withdraw", "t" + i + "-withdraw", 1));

        assertBalances(300, 500);
    }

    // ---- when it can't work ----

    @Test
    void refusesToTakeMoreThanThereIs() throws Exception {
        assertRefused(409, move("Sweta", "withdraw", "t1-withdraw", 501));
        assertBalances(500, 500);

        // It didn't work, so the same ID can be used again once there's enough.
        move("Sweta", "deposit", "top-up", 1);
        assertEquals(200, move("Sweta", "withdraw", "t1-withdraw", 501).statusCode());
        assertBalances(0, 500);
    }

    @Test
    void whileOneBankIsDownTheOtherStillWorks() throws Exception {
        assertEquals(200, setStatus("Sam", "down").statusCode());

        assertRefused(503, move("Sam", "deposit", "t1-deposit", 50));
        assertEquals(200, move("Sweta", "withdraw", "t1-withdraw", 50).statusCode());
        assertBalances(450, 500);

        setStatus("Sam", "open");
        assertEquals(200, move("Sam", "deposit", "t1-deposit", 50).statusCode());
        assertBalances(450, 550);
    }

    @Test
    void aClosedAccountRefusesNewMoney() throws Exception {
        setStatus("Sam", "closed");

        assertRefused(409, move("Sam", "deposit", "t1-deposit", 50));

        assertBalances(500, 500);
    }

    @Test
    void everyAccountFollowsTheSameRules() throws Exception {
        for (String name : List.of("Sweta", "Sam")) {
            for (String action : List.of("withdraw", "deposit")) {
                setStatus(name, "down");
                assertRefused(503, move(name, action, name + action, 50));
                setStatus(name, "closed");
                assertRefused(409, move(name, action, name + action, 50));
            }
        }

        assertBalances(500, 500);
    }

    @Test
    void moneyThatArrivedStaysArrivedAfterTheAccountCloses() throws Exception {
        move("Sam", "deposit", "t1-deposit", 50);
        setStatus("Sam", "closed");

        // If this were refused, the transfer would refund money that Sam already has.
        assertEquals(200, move("Sam", "deposit", "t1-deposit", 50).statusCode());

        assertBalances(500, 550);
    }

    @Test
    void refusesRequestsThatMakeNoSense() throws Exception {
        assertRefused(404, move("Bob", "withdraw", "t1", 50));
        assertRefused(400, move("Sweta", "withdraw", "t1", 0));
        assertRefused(400, move("Sam", "deposit", "t1", -50));
        assertRefused(400, setStatus("Sam", "on holiday"));
        assertRefused(404, setStatus("Bob", "down"));
        for (String body : List.of("not json", "", "{\"amount\":50}", "{\"id\":\" \",\"amount\":50}", "{\"id\":\"t1\"}")) {
            assertRefused(400, send("POST", "/accounts/Sweta/withdraw", body));
        }
        assertRefused(400, send("POST", "/accounts/Sam/notifications", "{\"id\":\"n1\"}"));

        assertBalances(500, 500);
    }

    // ---- notifications and reset ----

    @Test
    void aNotificationArrivesOnceEvenIfTheAccountIsClosed() throws Exception {
        setStatus("Sam", "closed");
        for (int i = 0; i < 2; i++) {
            String body = "{\"id\":\"t1-notify-sam\",\"message\":\"Sweta sent you 50\"}";
            assertEquals(200, send("POST", "/accounts/Sam/notifications", body).statusCode());
        }

        assertEquals("[\"Sweta sent you 50\"]", account("Sam").get("notifications").toString());
        assertEquals("[]", account("Sweta").get("notifications").toString());
    }

    @Test
    void resetStartsOver() throws Exception {
        move("Sweta", "withdraw", "t1-withdraw", 50);
        send("POST", "/accounts/Sam/notifications", "{\"id\":\"n1\",\"message\":\"hello\"}");
        setStatus("Sam", "down");

        assertEquals(200, send("POST", "/reset", "").statusCode());

        assertBalances(500, 500);
        assertEquals("open", account("Sweta").get("status").asText());
        assertEquals("open", account("Sam").get("status").asText());
        assertEquals("[]", account("Sam").get("notifications").toString());
        // The IDs are forgotten as well.
        move("Sweta", "withdraw", "t1-withdraw", 50);
        assertBalances(450, 500);
    }

    // ---- helpers ----

    private HttpResponse<String> move(String name, String action, String id, int amount) throws Exception {
        return HTTP.send(moveRequest(name, action, id, amount), BodyHandlers.ofString());
    }

    private HttpRequest moveRequest(String name, String action, String id, int amount) {
        return request("POST", "/accounts/" + name + "/" + action, "{\"id\":\"" + id + "\",\"amount\":" + amount + "}");
    }

    private HttpResponse<String> setStatus(String name, String status) throws Exception {
        return send("PUT", "/accounts/" + name + "/status", "{\"status\":\"" + status + "\"}");
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return HTTP.send(request(method, path, body), BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
    }

    // Sends all the requests without waiting for answers in between, then checks that each one worked.
    private void atTheSameTime(int count, IntFunction<HttpRequest> request) {
        List<CompletableFuture<HttpResponse<String>>> answers = IntStream.range(0, count)
                .mapToObj(i -> HTTP.sendAsync(request.apply(i), BodyHandlers.ofString())).toList();
        answers.forEach(answer -> assertEquals(200, answer.join().statusCode()));
    }

    private JsonNode accounts() throws Exception {
        return JSON.readTree(send("GET", "/accounts", "").body());
    }

    private JsonNode account(String name) throws Exception {
        for (JsonNode account : accounts()) {
            if (account.get("name").asText().equals(name)) return account;
        }
        throw new AssertionError("No account called " + name);
    }

    private void assertBalances(int sweta, int sam) throws Exception {
        assertEquals("Sweta " + sweta + ", Sam " + sam,
                "Sweta " + account("Sweta").get("balance") + ", Sam " + account("Sam").get("balance"));
    }

    private static void assertRefused(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertFalse(JSON.readTree(response.body()).get("error").asText().isBlank());
    }
}
