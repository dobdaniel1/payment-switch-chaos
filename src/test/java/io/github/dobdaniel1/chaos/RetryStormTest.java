package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A terminal that times out and retries several times, all in flight together, on a slow database. */
class RetryStormTest extends ChaosTest {

    private static final int COPIES = 10;

    @Test
    @DisplayName("Check that 10 identical purchases in flight together on a slow database charge once")
    void identicalRequestsInFlightTogetherChargeOnce() throws Exception {
        // A slow database widens the window between the duplicate check and the insert.
        DATABASE.toxics().latency("slow-database", ToxicDirection.DOWNSTREAM, 200);
        Map<String, Object> request = purchase("TERMSTRM", 99_900);

        List<SwitchClient.Response> responses = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(COPIES);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<SwitchClient.Response>> calls = new ArrayList<>();
            for (int i = 0; i < COPIES; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    return terminal.authorize(request, Duration.ofSeconds(60));
                }));
            }
            go.countDown();
            for (Future<SwitchClient.Response> call : calls) {
                responses.add(call.get());
            }
        } finally {
            pool.shutdownNow();
        }

        Map<Integer, Long> byStatus = responses.stream().collect(Collectors.groupingBy(SwitchClient.Response::status, Collectors.counting()));
        Set<String> ids = responses.stream().map(SwitchClient.Response::id).collect(Collectors.toSet());
        assertAll(
                () -> assertEquals(Map.of(201, 1L, 200, (long) COPIES - 1), byStatus, "one created, the rest duplicates: " + responses),
                () -> assertEquals(1, ids.size(), "every response carries the same transaction: " + ids),
                () -> assertEquals(1, recorded(request).size(), "transactions for this terminal and STAN"));
    }
}
