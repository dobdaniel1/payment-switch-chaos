package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A terminal that does not know how its purchase ended reverses it by terminal and STAN, the
 * only identifiers it has. Whatever the order of events, the purchase must end up reversed once.
 */
class TerminalReversalTest extends ChaosTest {

    private static final Duration PATIENT = Duration.ofSeconds(30);

    @Test
    @DisplayName("Check that a terminal can reverse by STAN after a lost commit acknowledgement leaves the outcome unclear")
    void unclearOutcomeAfterALostCommitAcknowledgement() throws Exception {
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, 300);
        Map<String, Object> request = purchase("TERMREV1", 61_000);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        SwitchClient.Response first;
        try {
            Future<SwitchClient.Response> call = pool.submit(() -> direct.authorize(request, PATIENT));
            awaitCommit(request);
            DATABASE.disable();
            first = call.get();
        } finally {
            pool.shutdownNow();
        }
        DATABASE.enable();
        DATABASE.toxics().get("slow-database").remove();
        assertNotEquals(201, first.status(), "the outcome should have been unclear, got " + first);

        SwitchClient.Response reversal = reconnect().reverseByOriginal(request, NORMAL);
        assertAll(
                () -> assertEquals(200, reversal.status(), "reversal: " + reversal),
                () -> assertEquals("REVERSED", reversal.body().path("status").asText()),
                () -> assertSettlesNothing(request));
    }

    @Test
    @DisplayName("Check that a reversal that overtakes its purchase is recorded and applied when the purchase arrives")
    void reversalThatOvertakesItsPurchase() throws Exception {
        // The purchase is held for 2 s on its way to the switch; the reversal goes straight through.
        TERMINAL_LINK.toxics().latency("slow-terminal-line", ToxicDirection.UPSTREAM, 2_000);
        Map<String, Object> request = purchase("TERMREV2", 72_000);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<SwitchClient.Response> late = pool.submit(() -> terminal.authorize(request, PATIENT));
            Thread.sleep(200);
            SwitchClient.Response reversal = direct.reverseByOriginal(request, NORMAL);
            assertEquals(202, reversal.status(), "reversal recorded before the purchase arrived: " + reversal);

            SwitchClient.Response purchase = late.get();
            assertAll(
                    () -> assertEquals(201, purchase.status(), "late purchase: " + purchase),
                    () -> assertEquals("00", purchase.body().path("response_code").asText(), "the issuer approved"),
                    () -> assertEquals("REVERSED", purchase.body().path("status").asText(), "and the switch reversed it"),
                    () -> assertSettlesNothing(request));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Check that a purchase still running when the terminal gives up is reversed by its STAN")
    void terminalGivesUpWhileThePurchaseIsStillRunning() throws Exception {
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, 200);
        Map<String, Object> request = purchase("TERMREV3", 83_000);

        SwitchClient.Response first = direct.authorize(request, Duration.ofMillis(800));
        assertFalse(first.answered(), "the terminal should have given up, got " + first);
        SwitchClient.Response reversal = reconnect().reverseByOriginal(request, NORMAL);
        DATABASE.toxics().get("slow-database").remove();

        System.out.printf("terminal gave up mid-purchase: reversal %s, body %s%n", reversal, reversal.body());
        assertAll(
                () -> assertTrue(reversal.status() == 200 || reversal.status() == 202, "reversal: " + reversal),
                () -> assertSettlesNothing(request));
    }

    private static void awaitCommit(Map<String, Object> request) throws Exception {
        long deadline = System.nanoTime() + PATIENT.toNanos();
        while (committedRows(request) == 0) {
            if (System.nanoTime() > deadline) {
                fail("the purchase never committed");
            }
            Thread.sleep(20);
        }
    }

    /** The one transaction for this terminal and STAN ends reversed, and a batch close settles nothing. */
    private static void assertSettlesNothing(Map<String, Object> request) throws Exception {
        List<JsonNode> held = recorded(request);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (held.size() != 1 || !held.get(0).path("status").asText().equals("REVERSED")) {
            if (System.nanoTime() > deadline) {
                fail("expected one REVERSED transaction, found " + held);
            }
            Thread.sleep(200);
            held = recorded(request);
        }
        SwitchClient.Response batch = direct.send("POST", "/v1/settlement/batches", null, NORMAL);
        assertEquals(409, batch.status(), "nothing should be left to settle: " + batch);
    }
}
