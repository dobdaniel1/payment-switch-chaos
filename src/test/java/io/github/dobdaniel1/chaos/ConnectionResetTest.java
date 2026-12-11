package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Database connections are cut while purchases are in flight; terminals then retry the failures. */
class ConnectionResetTest extends ChaosTest {

    private static final Duration PATIENT = Duration.ofSeconds(60);

    @Test
    @DisplayName("Check that a purchase whose commit lands while its acknowledgement is lost is charged once on retry")
    void commitThatLandsWhileItsAcknowledgementIsLostIsNotChargedTwice() throws Exception {
        // Replies are held for 300 ms, so once the commit is visible in Postgres its acknowledgement
        // is still inside the proxy. Cutting then means the money moved but the switch never heard.
        // The whole purchase stays inside the switch's 4 s deadline.
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, 300);
        Map<String, Object> request = purchase("TERMACK1", 45_000);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        SwitchClient.Response first;
        try {
            Future<SwitchClient.Response> call = pool.submit(() -> direct.authorize(request, PATIENT));
            long deadline = System.nanoTime() + PATIENT.toNanos();
            while (committedRows(request) == 0) {
                if (System.nanoTime() > deadline) {
                    fail("the purchase never committed");
                }
                Thread.sleep(20);
            }
            // Disabling the proxy closes every connection and drops what it holds. A reset_peer toxic
            // does not: data already inside the latency toxic is still delivered.
            DATABASE.disable();
            first = call.get();
        } finally {
            pool.shutdownNow();
        }
        DATABASE.enable();
        DATABASE.toxics().get("slow-database").remove();
        assertNotEquals(201, first.status(), "the commit acknowledgement should have been lost, got " + first);

        SwitchClient.Response retry = reconnect().authorize(request, NORMAL);
        List<JsonNode> held = recorded(request);
        System.out.printf("lost commit acknowledgement: switch answered %s, retry %s%n", first, retry);
        assertAll(
                () -> assertEquals(200, retry.status(), "retry: " + retry),
                () -> assertTrue(retry.body().path("duplicate").asBoolean(), "retry flagged as a duplicate"),
                () -> assertEquals("APPROVED", retry.body().path("status").asText(), "retry carries the approval"),
                () -> assertEquals(1, held.size(), "transactions for this terminal and STAN"),
                () -> assertEquals(held.get(0).path("id").asText(), retry.id(), "retry returns the committed one"));
    }

    @Test
    @DisplayName("Check that database connections cut at random points leave no partial records and the switch recovers")
    void cutsAtRandomPointsLeaveNoPartialRecordsAndTheSwitchRecovers() throws Exception {
        int purchases = 30;
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, 100);
        List<Map<String, Object>> requests = new ArrayList<>();
        List<SwitchClient.Response> firstTry = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(purchases);
        try {
            List<Future<SwitchClient.Response>> calls = new ArrayList<>();
            for (int i = 0; i < purchases; i++) {
                var request = purchase("TERMRSET", 30_000);
                requests.add(request);
                calls.add(pool.submit(() -> direct.authorize(request, PATIENT)));
            }
            Thread.sleep(300);
            DATABASE.toxics().resetPeer("cut-connections", ToxicDirection.DOWNSTREAM, 0);
            Thread.sleep(300);
            DATABASE.toxics().get("cut-connections").remove();
            for (var call : calls) {
                firstTry.add(call.get());
            }
        } finally {
            pool.shutdownNow();
        }
        DATABASE.toxics().get("slow-database").remove();

        long failed = firstTry.stream().filter(r -> r.status() != 201).count();
        assertTrue(failed > 0, "the cut hit no request, so this run proves nothing");

        List<Executable> checks = new ArrayList<>();
        int createdOnRetry = 0;
        int alreadyCommitted = 0;
        for (int i = 0; i < purchases; i++) {
            var request = requests.get(i);
            var first = firstTry.get(i);
            if (first.status() != 201) {
                var retry = reconnect().authorize(request, NORMAL);
                createdOnRetry += retry.status() == 201 ? 1 : 0;
                alreadyCommitted += retry.status() == 200 ? 1 : 0;
                checks.add(() -> assertTrue(retry.status() == 201
                                || (retry.status() == 200 && retry.body().path("duplicate").asBoolean()),
                        "retry of STAN " + request.get("stan") + " after " + first + ": " + retry));
            }
            int held = recorded(request).size();
            checks.add(() -> assertEquals(1, held, "transactions for STAN " + request.get("stan")));
        }
        System.out.printf("random cuts: %d of %d purchases failed; retries created %d, found %d already committed%n",
                failed, purchases, createdOnRetry, alreadyCommitted);
        SwitchClient.Response fresh = direct.authorize(purchase("TERMRSET", 1_000), NORMAL);
        checks.add(() -> assertEquals(201, fresh.status(), "a new purchase after the cut, without restarting: " + fresh));
        assertAll(checks);
    }
}
