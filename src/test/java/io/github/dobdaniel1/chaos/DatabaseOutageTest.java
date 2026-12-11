package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The database becomes unreachable, then comes back. */
class DatabaseOutageTest extends ChaosTest {

    @Test
    @DisplayName("Check that purchases fail fast while the database is down")
    void failsFastWhileTheDatabaseIsDown() throws IOException {
        DATABASE.disable();
        SwitchClient.Response r = direct.authorize(purchase("TERMDOWN", 10_000), Duration.ofSeconds(15));
        assertTrue(r.answered() && r.status() >= 500, "expected a server error, got " + r);
        assertTrue(r.elapsed().compareTo(Duration.ofSeconds(5)) < 0, "took " + r.elapsed().toMillis() + " ms to fail");
    }

    @Test
    @DisplayName("Check that readiness reports a database outage")
    void readinessReportsTheOutage() throws IOException {
        DATABASE.disable();
        // Orchestrators route traffic by readiness; "ok" here sends terminals to a switch that cannot authorize.
        SwitchClient.Response ready = direct.ready(Duration.ofSeconds(5));
        assertNotEquals(200, ready.status(), "readiness says ok while the database is unreachable: " + ready);
        assertTrue(ready.answered() && ready.elapsed().compareTo(Duration.ofSeconds(2)) < 0, "readiness answered " + ready);
        // Liveness stays up: restarting the switch would not bring the database back.
        assertEquals(200, direct.health(Duration.ofSeconds(5)).status(), "liveness");
    }

    @Test
    @DisplayName("Check that the switch recovers without a restart when the database comes back")
    void recoversWithoutARestart() throws Exception {
        DATABASE.disable();
        direct.authorize(purchase("TERMDOWN", 10_000), Duration.ofSeconds(15));
        DATABASE.enable();

        SwitchClient.Response after = null;
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            after = direct.authorize(purchase("TERMDOWN", 10_000), NORMAL);
            if (after.status() == 201) {
                break;
            }
            Thread.sleep(500);
        }
        assertEquals(201, after.status(), "no successful purchase within 15 s of the database returning: " + after);
    }
}
