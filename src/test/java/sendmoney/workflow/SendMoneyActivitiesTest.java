package sendmoney.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.temporal.failure.ApplicationFailure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import sendmoney.bank.Bank;
import sendmoney.bank.FakeBank;
import sendmoney.model.ActivitiesInput.AddNotificationActivityInput;
import sendmoney.model.ActivitiesInput.DepositActivityInput;
import sendmoney.model.ActivitiesInput.WithdrawActivityInput;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Runs the activities against the fake bank. Each test gets a new bank on a free port.
@Timeout(15)
class SendMoneyActivitiesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private Javalin bank;
    private SendMoneyActivities activities;

    @BeforeEach
    void startBank() {
        bank = FakeBank.createApp(new Bank()).start(0);
        activities = new SendMoneyActivitiesImpl("http://localhost:" + bank.port());
    }

    @AfterEach
    void stopBank() {
        bank.stop();
    }

    @Test
    void withdrawTakesTheMoneyOnce() throws Exception {
        activities.withdraw(new WithdrawActivityInput("Sweta", "t1-withdraw", 50));
        activities.withdraw(new WithdrawActivityInput("Sweta", "t1-withdraw", 50)); // the same ID, like a retry

        assertEquals(450, account("Sweta").get("balance").asInt());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    @Test
    void depositAddsTheMoneyOnce() throws Exception {
        activities.deposit(new DepositActivityInput("Sam", "t1-deposit", 50));
        activities.deposit(new DepositActivityInput("Sam", "t1-deposit", 50)); // the same ID, like a retry

        assertEquals(500, account("Sweta").get("balance").asInt());
        assertEquals(550, account("Sam").get("balance").asInt());
    }

    @Test
    void addNotificationSendsItOnce() throws Exception {
        activities.addNotification(new AddNotificationActivityInput("Sam", "t1-notification-Sam", "Hello Sam"));
        activities.addNotification(new AddNotificationActivityInput("Sam", "t1-notification-Sam", "Hello Sam"));

        assertEquals("[\"Hello Sam\"]", account("Sam").get("notifications").toString());
        assertEquals("[]", account("Sweta").get("notifications").toString());
    }

    // ---- which failures Temporal tries again ----

    @Test
    void aBankThatIsDownIsTriedAgain() throws Exception {
        HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + bank.port() + "/accounts/Sam/status"))
                .PUT(HttpRequest.BodyPublishers.ofString("{\"status\":\"down\"}")).build(), BodyHandlers.ofString());

        // A normal exception, which Temporal retries.
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> activities.deposit(new DepositActivityInput("Sam", "t1-deposit", 50)));

        assertTrue(failure.getMessage().contains("Sam's bank is down"), failure.getMessage());
        assertEquals(500, account("Sam").get("balance").asInt());
    }

    @Test
    void aBankThatCantBeReachedIsTriedAgain() {
        bank.stop();

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> activities.deposit(new DepositActivityInput("Sam", "t1-deposit", 50)));

        // Also a normal exception: the connection error, wrapped.
        assertInstanceOf(IOException.class, failure.getCause());
    }

    @Test
    void aRefusalIsNotTriedAgain() throws Exception {
        ApplicationFailure failure = assertThrows(ApplicationFailure.class,
                () -> activities.withdraw(new WithdrawActivityInput("Sweta", "t1-withdraw", 501)));

        assertTrue(failure.isNonRetryable());
        assertTrue(failure.getMessage().contains("Not enough money"), failure.getMessage());
        assertEquals(500, account("Sweta").get("balance").asInt());
    }

    private JsonNode account(String name) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + bank.port() + "/accounts")).build();
        for (JsonNode account : JSON.readTree(HTTP.send(request, BodyHandlers.ofString()).body())) {
            if (account.get("name").asText().equals(name)) return account;
        }
        throw new AssertionError("There's no account called " + name);
    }
}
