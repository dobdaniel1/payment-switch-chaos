package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The switch processes a request but its answer never reaches the terminal, which retries. */
class LostResponseTest extends ChaosTest {

    @Test
    @DisplayName("Check that a purchase retried after a lost response is charged once and returned as a duplicate")
    void retriedPurchaseAfterALostResponseIsNotChargedTwice() throws IOException {
        Map<String, Object> request = purchase("TERMLOST", 125_000);
        TERMINAL_LINK.toxics().timeout("lose-responses", ToxicDirection.DOWNSTREAM, 0);

        SwitchClient.Response first = terminal.authorize(request, Duration.ofSeconds(3));
        assertFalse(first.answered(), "the response should have been lost, got " + first);
        assertEquals(1, recorded(request).size(), "the switch processed the purchase before the answer was lost");

        TERMINAL_LINK.toxics().get("lose-responses").remove();
        SwitchClient.Response retry = terminal.authorize(request, NORMAL);

        List<JsonNode> held = recorded(request);
        assertAll(
                () -> assertEquals(200, retry.status(), "retry: " + retry),
                () -> assertTrue(retry.body().path("duplicate").asBoolean(), "retry flagged as a duplicate"),
                () -> assertEquals(1, held.size(), "transactions for this terminal and STAN"),
                () -> assertEquals(held.get(0).path("id").asText(), retry.id(), "retry returns the original"));
    }

    @Test
    @DisplayName("Check that a reversal retried after a lost response is applied once")
    void retriedReversalAfterALostResponseIsSafe() throws IOException {
        Map<String, Object> request = purchase("TERMLOST", 80_000);
        String id = direct.authorize(request, NORMAL).id();
        TERMINAL_LINK.toxics().timeout("lose-responses", ToxicDirection.DOWNSTREAM, 0);

        SwitchClient.Response first = terminal.reverse(id, Duration.ofSeconds(3));
        assertFalse(first.answered(), "the response should have been lost, got " + first);
        assertEquals("REVERSED", recorded(request).get(0).path("status").asText(), "the switch reversed it");

        TERMINAL_LINK.toxics().get("lose-responses").remove();
        SwitchClient.Response retry = terminal.reverse(id, NORMAL);
        assertAll(
                () -> assertEquals(200, retry.status(), "retry: " + retry),
                () -> assertEquals("REVERSED", retry.body().path("status").asText()),
                () -> assertEquals(1, recorded(request).size(), "still one transaction"));
    }
}
