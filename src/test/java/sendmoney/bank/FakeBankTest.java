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
import java.util.Map;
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
        app = FakeBank.createApp(new Bank()).start(0);
    }

    @AfterEach
    void stopBank() {
        app.stop();
    }

    @Test
    void bothAccountsStartWith500() throws Exception {
        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
        assertEquals("open", account("Sweta").get("status").asText());
        assertEquals("open", account("Sam").get("status").asText());
    }

    @Test
    void withdrawAndDepositMoveTheMoney() throws Exception {
        HttpResponse<String> withdrawn = send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 50));
        assertEquals(200, withdrawn.statusCode());
        assertEquals(450, JSON.readTree(withdrawn.body()).get("balance").asInt());
        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());

        assertEquals(200, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50)).statusCode());
        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(550, account("Sam").get("balance").asInt());
    }

    // ---- the same ID counts once ----

    @Test
    void askingAgainWithTheSameIdMovesTheMoneyOnce() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(200, send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 50)).statusCode());
            assertEquals(200, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50)).statusCode());
        }

        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(550, account("Sam").get("balance").asInt());
    }

    @Test
    void theSameIdAtTheSameMomentMovesTheMoneyOnce() throws Exception {
        atTheSameTime(40, i -> request("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 1)));

        assertEquals(499, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    @Test
    void differentTransfersAtTheSameMomentAllCount() throws Exception {
        // 200 in groups of 40, because a Mac drops some connections if they all open at once.
        for (int start = 0; start < 200; start += 40) {
            int first = start;
            atTheSameTime(40, i -> request("POST", "/accounts/Sweta/withdraw",
                    Map.of("id", "t" + (first + i) + "-withdraw", "amount", 1)));
        }

        assertEquals(300, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    // ---- when it can't work ----

    @Test
    void refusesToTakeMoreThanThereIs() throws Exception {
        assertRefused(409, send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 501)));
        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());

        // It didn't work, so the same ID can be used again once there's enough.
        send("POST", "/accounts/Sweta/deposit", Map.of("id", "top-up", "amount", 1));
        assertEquals(200, send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 501)).statusCode());
        assertEquals(0, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    @Test
    void whileOneBankIsDownTheOtherStillWorks() throws Exception {
        assertEquals(200, send("PUT", "/accounts/Sam/status", Map.of("status", "down")).statusCode());

        assertRefused(503, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50)));
        assertEquals(200, send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 50)).statusCode());
        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());

        send("PUT", "/accounts/Sam/status", Map.of("status", "open"));
        assertEquals(200, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50)).statusCode());
        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(550, account("Sam").get("balance").asInt());
    }

    @Test
    void aClosedAccountRefusesNewMoney() throws Exception {
        send("PUT", "/accounts/Sam/status", Map.of("status", "closed"));

        assertRefused(409, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50)));

        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    @Test
    void everyAccountFollowsTheSameRules() throws Exception {
        for (String name : List.of("Sweta", "Sam")) {
            for (String action : List.of("withdraw", "deposit")) {
                send("PUT", "/accounts/" + name + "/status", Map.of("status", "down"));
                assertRefused(503, send("POST", "/accounts/" + name + "/" + action, Map.of("id", name + action, "amount", 50)));
                send("PUT", "/accounts/" + name + "/status", Map.of("status", "closed"));
                assertRefused(409, send("POST", "/accounts/" + name + "/" + action, Map.of("id", name + action, "amount", 50)));
            }
        }

        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    @Test
    void moneyThatArrivedStaysArrivedAfterTheAccountCloses() throws Exception {
        send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50));
        send("PUT", "/accounts/Sam/status", Map.of("status", "closed"));

        // If this were refused, the transfer would refund money that Sam already has.
        assertEquals(200, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1-deposit", "amount", 50)).statusCode());

        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(550, account("Sam").get("balance").asInt());
    }

    @Test
    void refusesRequestsThatMakeNoSense() throws Exception {
        assertRefused(404, send("POST", "/accounts/Bob/withdraw", Map.of("id", "t1", "amount", 50)));
        assertRefused(400, send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1", "amount", 0)));
        assertRefused(400, send("POST", "/accounts/Sam/deposit", Map.of("id", "t1", "amount", -50)));
        assertRefused(400, send("PUT", "/accounts/Sam/status", Map.of("status", "on holiday")));
        assertRefused(404, send("PUT", "/accounts/Bob/status", Map.of("status", "down")));
        for (String body : List.of("not json", "", "{\"amount\":50}", "{\"id\":\" \",\"amount\":50}", "{\"id\":\"t1\"}")) {
            assertRefused(400, send("POST", "/accounts/Sweta/withdraw", body));
        }
        assertRefused(400, send("POST", "/accounts/Sam/notifications", Map.of("id", "n1")));

        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    // ---- notifications and reset ----

    @Test
    void aNotificationArrivesOnceEvenIfTheAccountIsClosed() throws Exception {
        send("PUT", "/accounts/Sam/status", Map.of("status", "closed"));
        for (int i = 0; i < 2; i++) {
            assertEquals(200, send("POST", "/accounts/Sam/notifications",
                    Map.of("id", "t1-notify-sam", "message", "Sweta sent you 50")).statusCode());
        }

        assertEquals("[\"Sweta sent you 50\"]", account("Sam").get("notifications").toString());
        assertEquals("[]", account("Sweta").get("notifications").toString());
    }

    @Test
    void resetStartsOver() throws Exception {
        send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 50));
        send("POST", "/accounts/Sam/notifications", Map.of("id", "n1", "message", "hello"));
        send("PUT", "/accounts/Sam/status", Map.of("status", "down"));

        assertEquals(200, send("POST", "/reset", "").statusCode());

        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
        assertEquals("open", account("Sweta").get("status").asText());
        assertEquals("open", account("Sam").get("status").asText());
        assertEquals("[]", account("Sam").get("notifications").toString());
        // The IDs are forgotten as well.
        send("POST", "/accounts/Sweta/withdraw", Map.of("id", "t1-withdraw", "amount", 50));
        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    // ---- helpers ----

    // Sends a request. The body is turned into JSON, unless it's already text.
    private HttpResponse<String> send(String method, String path, Object body) throws Exception {
        return HTTP.send(request(method, path, body), BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, Object body) {
        String text = body instanceof String ? (String) body : JSON.valueToTree(body).toString();
        return HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(text))
                .build();
    }

    // Sends all the requests without waiting for answers in between, then checks that each one worked.
    private void atTheSameTime(int count, IntFunction<HttpRequest> request) {
        List<CompletableFuture<HttpResponse<String>>> answers = IntStream.range(0, count)
                .mapToObj(i -> HTTP.sendAsync(request.apply(i), BodyHandlers.ofString())).toList();
        answers.forEach(answer -> assertEquals(200, answer.join().statusCode()));
    }

    private JsonNode account(String name) throws Exception {
        HttpResponse<String> accounts = send("GET", "/accounts", "");
        for (JsonNode account : JSON.readTree(accounts.body())) {
            if (account.get("name").asText().equals(name)) return account;
        }
        throw new AssertionError("No account called " + name);
    }

    private static void assertRefused(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertFalse(JSON.readTree(response.body()).get("error").asText().isBlank());
    }
}
