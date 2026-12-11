package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The database accepts connections but never answers, as when it hangs or a network device
 * drops traffic. A terminal waits a few seconds at most, so the switch must answer within that.
 */
class DatabaseStallTest extends ChaosTest {

    private static final Duration TERMINAL_PATIENCE = Duration.ofSeconds(5);

    @AfterEach
    void restartStuckSwitch() throws IOException {
        // Requests stuck on the stalled connections never finish, so start from a clean switch.
        for (var toxic : DATABASE.toxics().getAll()) {
            toxic.remove();
        }
        restartSwitch();
    }

    @Test
    @DisplayName("Check that a purchase is answered within the terminal timeout (5 s) while the database stalls")
    void answersWithinTheTerminalTimeout() throws IOException {
        DATABASE.toxics().timeout("stall", ToxicDirection.DOWNSTREAM, 0);
        SwitchClient.Response r = direct.authorize(purchase("TERMSTAL", 10_000), Duration.ofSeconds(20));
        assertTrue(r.answered() && r.elapsed().compareTo(TERMINAL_PATIENCE) < 0,
                "the switch should answer (even with an error) within " + TERMINAL_PATIENCE.toSeconds() + " s, got " + r);
    }

    @Test
    @DisplayName("Check that the health check keeps answering while purchases are stuck on a stalled database")
    void healthCheckStaysResponsiveWhileRequestsAreStuck() throws Exception {
        DATABASE.toxics().timeout("stall", ToxicDirection.DOWNSTREAM, 0);
        ExecutorService pool = Executors.newFixedThreadPool(60);
        try {
            for (int i = 0; i < 60; i++) {
                var request = purchase("TERMSTAL", 10_000);
                pool.submit(() -> direct.authorize(request, Duration.ofSeconds(30)));
            }
            Thread.sleep(2_000);
            SwitchClient.Response health = direct.health(Duration.ofSeconds(3));
            assertTrue(health.answered(), "health check did not answer while purchases were stuck: " + health);
        } finally {
            pool.shutdownNow();
        }
    }
}
