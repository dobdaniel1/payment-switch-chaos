package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Every database reply is delayed. The switch must stay correct, only slower. */
class SlowDatabaseTest extends ChaosTest {

    private static final int DELAY_MS = 100;
    private static final Duration PATIENT = Duration.ofSeconds(60);

    @Test
    @DisplayName("Check that purchase, reversal and settlement stay correct on a slow database")
    void fullLifecycleStaysCorrect() throws IOException {
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, DELAY_MS).setJitter(20);

        SwitchClient.Response first = direct.authorize(purchase("TERMSLOW", 50_000), PATIENT);
        SwitchClient.Response second = direct.authorize(purchase("TERMSLOW", 20_000), PATIENT);
        SwitchClient.Response reversal = direct.reverse(first.id(), PATIENT);
        SwitchClient.Response batch = direct.send("POST", "/v1/settlement/batches", null, PATIENT);

        System.out.printf("slow database (%d ms per reply): purchase %s, reversal %s, batch %s%n",
                DELAY_MS, first, reversal, batch);
        assertAll(
                () -> assertEquals(201, first.status(), "purchase: " + first),
                () -> assertEquals("00", first.body().path("response_code").asText()),
                () -> assertEquals(201, second.status(), "second purchase: " + second),
                () -> assertEquals("REVERSED", reversal.body().path("status").asText(), "reversal: " + reversal),
                () -> assertEquals(201, batch.status(), "batch: " + batch),
                () -> assertEquals(1, batch.body().path("transaction_count").asInt(), "only the unreversed purchase settles"),
                () -> assertEquals(20_000, batch.body().path("totals").path("566").path("net").asLong(), "net settled"),
                () -> assertTrue(first.elapsed().compareTo(Duration.ofSeconds(5)) < 0, "purchase took " + first.elapsed().toMillis() + " ms"));
    }

    @Test
    @DisplayName("Check that concurrent purchases on a slow database all complete")
    void concurrentPurchasesAllComplete() throws Exception {
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, DELAY_MS);
        int count = 30;
        List<SwitchClient.Response> responses = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            List<Future<SwitchClient.Response>> calls = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                var request = purchase("TERMSLOW", 10_000);
                calls.add(pool.submit(() -> direct.authorize(request, PATIENT)));
            }
            for (var call : calls) {
                responses.add(call.get());
            }
        } finally {
            pool.shutdownNow();
        }
        long ok = responses.stream().filter(r -> r.status() == 201).count();
        long slowest = responses.stream().mapToLong(r -> r.elapsed().toMillis()).max().orElse(0);
        System.out.printf("slow database: %d of %d concurrent purchases created, slowest %d ms%n", ok, count, slowest);
        assertEquals(count, ok, "every purchase created: " + responses);
    }
}
