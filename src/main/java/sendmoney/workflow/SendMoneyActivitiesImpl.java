package sendmoney.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.temporal.activity.Activity;
import io.temporal.failure.ApplicationFailure;
import sendmoney.model.ActivitiesInput;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

public class SendMoneyActivitiesImpl implements SendMoneyActivities {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private final String bankUrl;

    public SendMoneyActivitiesImpl (String bankUrl) {
        this.bankUrl = bankUrl;
    }

    @Override
    public void withdraw(ActivitiesInput.WithdrawActivityInput withdrawActivityInput) {
        post(
                "/accounts/" + withdrawActivityInput.name() + "/withdraw",
                Map.of("id", withdrawActivityInput.id(), "amount", withdrawActivityInput.amount())
        );
    }

    @Override
    public void deposit(ActivitiesInput.DepositActivityInput depositActivityInput) {
        post(
                "/accounts/" + depositActivityInput.name() + "/deposit",
                Map.of("id", depositActivityInput.id(), "amount", depositActivityInput.amount())
        );
    }

    @Override
    public void addNotification(ActivitiesInput.AddNotificationActivityInput addNotificationActivityInput) {
        post(
                "/accounts/" + addNotificationActivityInput.name() + "/notifications",
                Map.of("id", addNotificationActivityInput.id(), "message", addNotificationActivityInput.message())
        );
    }

    private void post(String path, Map<String, Object> body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(bankUrl + path))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) return;

            // The bank says why in its answer, like { "error": "Sam's bank is down" }.
            String reason = json.readTree(response.body()).path("error").asText();
            if (response.statusCode() >= 500) {
                // The bank is down. Temporal will try again.
                throw new IllegalStateException(reason);
            }
            // The bank said no, like "Not enough money". Trying again can't help.
            throw ApplicationFailure.newNonRetryableFailure(reason, "Refused");
        } catch (IOException | InterruptedException e) {
            throw Activity.wrap(e); // the bank couldn't be reached, so Temporal will try again
        }
    }
}
