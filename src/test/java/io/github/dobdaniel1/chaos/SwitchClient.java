package io.github.dobdaniel1.chaos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** HTTP client for the switch that reports network failures as outcomes instead of throwing. */
final class SwitchClient {

    /** status is -1 when no HTTP response arrived; error then says why. */
    record Response(int status, JsonNode body, String error, Duration elapsed) {
        boolean answered() {
            return status > 0;
        }

        String id() {
            return body == null ? null : body.path("id").asText(null);
        }

        @Override
        public String toString() {
            return (answered() ? "HTTP " + status : "no response (" + error + ")") + " after " + elapsed.toMillis() + " ms";
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    // HTTP/1.1: the default HTTP/2 upgrade on plain http is rejected by uvicorn.
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final String baseUrl;

    SwitchClient(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    Response authorize(Map<String, Object> body, Duration timeout) {
        return send("POST", "/v1/transactions", body, timeout);
    }

    Response reverse(String txnId, Duration timeout) {
        return send("POST", "/v1/transactions/" + txnId + "/reversal", null, timeout);
    }

    Response transactions() {
        return send("GET", "/v1/transactions?limit=500", null, Duration.ofSeconds(10));
    }

    /** Reversal by terminal and STAN, for a terminal that never got the transaction id. */
    Response reverseByOriginal(Map<String, Object> purchase, Duration timeout) {
        return send("POST", "/v1/reversals",
                Map.of("terminal_id", purchase.get("terminal_id"), "stan", purchase.get("stan")), timeout);
    }

    Response health(Duration timeout) {
        return send("GET", "/health", null, timeout);
    }

    Response ready(Duration timeout) {
        return send("GET", "/ready", null, timeout);
    }

    Response reset() {
        return send("POST", "/v1/admin/reset", null, Duration.ofSeconds(10));
    }

    Response send(String method, String path, Object body, Duration timeout) {
        long start = System.nanoTime();
        try {
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + ChaosTest.OPERATOR_KEY)
                    .method(method, publisher)
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), parse(response.body()), null, since(start));
        } catch (IOException e) {
            return new Response(-1, null, e.getClass().getSimpleName(), since(start));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Response(-1, null, "interrupted", since(start));
        }
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }

    private static JsonNode parse(String text) {
        if (text.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(text);
        } catch (IOException notJson) {
            return TextNode.valueOf(text);
        }
    }
}
