package sendmoney.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

// What the server needs from the bank: reading the accounts, changing a status and starting over.
// It never moves money. Only the worker does that.
class BankClient {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private final String bankUrl;

    BankClient(String bankUrl) {
        this.bankUrl = bankUrl;
    }

    JsonNode accounts() {
        return call("GET", "/accounts", "");
    }

    boolean hasAccount(String name) {
        for (JsonNode account : accounts()) {
            if (account.path("name").asText().equals(name)) return true;
        }
        return false;
    }

    void setStatus(String name, String status) {
        String path = "/accounts/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "/status";
        call("PUT", path, json.valueToTree(Map.of("status", status)).toString());
    }

    void reset() {
        call("POST", "/reset", "");
    }

    private JsonNode call(String method, String path, String body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(bankUrl + path))
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode answer = json.readTree(response.body());
            if (response.statusCode() != 200) {
                throw new ApiException(response.statusCode(), answer.path("error").asText());
            }
            return answer;
        } catch (IOException e) {
            throw new ApiException(503, "The fake bank isn't running. Start it with: make fake-bank");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "The server is stopping");
        }
    }
}
