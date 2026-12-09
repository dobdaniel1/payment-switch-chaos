package io.github.dobdaniel1.chaos;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.Toxic;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

/**
 * One environment shared by every test class:
 *
 * <pre>
 *   test ──▶ toxiproxy:8667 ──▶ switch:8000 ──▶ toxiproxy:8666 ──▶ postgres:5432
 *   test ─────────────────────▶ switch:8000   (direct, never faulted, used to check state)
 * </pre>
 */
abstract class ChaosTest {

    static final Duration NORMAL = Duration.ofSeconds(10);
    static final String VISA = "4111111111111111";

    private static final Network NETWORK = Network.newNetwork();
    static final String OPERATOR_KEY = "chaos-operator-key";

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("switch").withUsername("switch").withPassword("switch")
            .withNetwork(NETWORK).withNetworkAliases("postgres");
    private static final ToxiproxyContainer TOXIPROXY = new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.12.0")
            .withNetwork(NETWORK).withNetworkAliases("toxiproxy");
    private static final GenericContainer<?> SWITCH = new GenericContainer<>(switchImage())
            .withNetwork(NETWORK).withNetworkAliases("switch")
            .withEnv("DATABASE_URL", "postgresql+psycopg://switch:switch@toxiproxy:8666/switch")
            .withEnv("PAN_HASH_KEY", "chaos-test-key")
            .withEnv("OPERATOR_KEY", OPERATOR_KEY)
            .withExposedPorts(8000)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

    /** Between the switch and its database. */
    static final Proxy DATABASE;
    /** Between the terminal (this test) and the switch. */
    static final Proxy TERMINAL_LINK;
    /** Requests that go through TERMINAL_LINK. */
    static SwitchClient terminal;
    /** Requests that bypass every fault, for setup and for checking what the switch really holds. */
    static SwitchClient direct;

    private static final AtomicInteger STAN = new AtomicInteger();

    static {
        POSTGRES.start();
        TOXIPROXY.start();
        ToxiproxyClient toxiproxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getControlPort());
        try {
            DATABASE = toxiproxy.createProxy("database", "0.0.0.0:8666", "postgres:5432");
            TERMINAL_LINK = toxiproxy.createProxy("terminal", "0.0.0.0:8667", "switch:8000");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        SWITCH.start();
        connectClients();
    }

    private static ImageFromDockerfile switchImage() {
        Path dir = Path.of(System.getProperty("switchDir", "../payment-switch-simulator")).toAbsolutePath().normalize();
        // Only what the Dockerfile copies, so a local .venv never enters the build context.
        return new ImageFromDockerfile("payment-switch-chaos/switch", false)
                .withFileFromPath("Dockerfile", dir.resolve("Dockerfile"))
                .withFileFromPath("pyproject.toml", dir.resolve("pyproject.toml"))
                .withFileFromPath("app", dir.resolve("app"));
    }

    private static void connectClients() {
        terminal = new SwitchClient("http://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(8667));
        direct = new SwitchClient("http://" + SWITCH.getHost() + ":" + SWITCH.getMappedPort(8000));
    }

    /**
     * A new connection, as a terminal makes after a failure. The switch closes a connection after an
     * unhandled 500, so reusing a pooled one would fail before the request is even sent.
     */
    static SwitchClient reconnect() {
        return new SwitchClient("http://" + SWITCH.getHost() + ":" + SWITCH.getMappedPort(8000));
    }

    /** For faults the switch cannot recover from by itself. */
    static void restartSwitch() {
        SWITCH.stop();
        SWITCH.start();
        connectClients();
    }

    @BeforeEach
    void healNetworkAndResetData() throws IOException {
        for (Proxy proxy : List.of(DATABASE, TERMINAL_LINK)) {
            for (Toxic toxic : proxy.toxics().getAll()) {
                toxic.remove();
            }
            proxy.enable();
        }
        // Fresh clients, so no test inherits a connection the switch closed after an error.
        connectClients();
        assertEquals(204, direct.reset().status(), "reset before test");
    }

    static Map<String, Object> purchase(String terminalId, long amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "purchase");
        body.put("pan", VISA);
        body.put("expiry", "3012");
        body.put("amount", amount);
        body.put("currency", "566");
        body.put("stan", "%06d".formatted(STAN.incrementAndGet() % 1_000_000));
        body.put("terminal_id", terminalId);
        body.put("merchant_id", "MERCHANTCHAOS01");
        return body;
    }

    /**
     * Committed rows for one terminal and STAN, read straight from Postgres around every proxy.
     * Another session sees a row only once its commit has finished.
     */
    static int committedRows(Map<String, Object> request) throws SQLException {
        try (Connection db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "switch", "switch");
             PreparedStatement q = db.prepareStatement("SELECT count(*) FROM transactions WHERE terminal_id = ? AND stan = ?")) {
            q.setString(1, (String) request.get("terminal_id"));
            q.setString(2, (String) request.get("stan"));
            try (ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** What the switch really holds for one terminal and STAN, read without faults. */
    static List<JsonNode> recorded(Map<String, Object> request) {
        SwitchClient.Response all = direct.transactions();
        assertEquals(200, all.status(), "listing transactions");
        List<JsonNode> matches = new ArrayList<>();
        all.body().forEach(t -> {
            if (t.path("terminal_id").asText().equals(request.get("terminal_id"))
                    && t.path("stan").asText().equals(request.get("stan"))) {
                matches.add(t);
            }
        });
        return matches;
    }
}
