package collab.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import collab.crdt.ReplicaId;
import collab.server.CollabApplication;
import collab.server.auth.AccessTokens;
import collab.server.log.DocumentLoader;
import collab.server.log.OperationLog;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts the real application and checks outcomes directly against its database. */
final class Backend {

    static final String SECRET = "a-test-secret-with-at-least-32-bytes";
    static final AccessTokens TOKENS =
            new AccessTokens(SECRET, Duration.ofHours(1), Clock.systemUTC());

    private Backend() {
    }

    static Map<String, String> environment(PostgreSQLContainer database) {
        return Map.of(
                "COLLAB_DB_URL", database.getJdbcUrl(),
                "COLLAB_DB_USER", database.getUsername(),
                "COLLAB_DB_PASSWORD", database.getPassword(),
                "COLLAB_TOKEN_SECRET", SECRET);
    }

    static ConfigurableApplicationContext start(PostgreSQLContainer database, String... extra) {
        List<String> arguments = new ArrayList<>(List.of("--server.port=0"));
        environment(database).forEach((name, value) -> arguments.add("--" + name + "=" + value));
        arguments.addAll(List.of(extra));
        return new SpringApplicationBuilder(CollabApplication.class).run(arguments.toArray(String[]::new));
    }

    static int port(ConfigurableApplicationContext application) {
        return application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    static UUID createDocument(HikariDataSource pool) {
        UUID documentId = UUID.randomUUID();
        new OperationLog(pool).createDocument(documentId, "Test");
        return documentId;
    }

    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting until " + what);
            }
            TimeUnit.MILLISECONDS.sleep(5);
        }
    }

    /** Every edit is stored exactly once, and every client shows exactly what the log replays to. */
    static void assertConverged(HikariDataSource pool, UUID documentId, List<ScriptedClient> clients)
            throws InterruptedException {
        OperationLog log = new OperationLog(pool);
        long edits = clients.stream().mapToLong(ScriptedClient::editCount).sum();
        await("all clients are synced at " + edits + ", now " + clients.stream()
                        .map(client -> client.waiting() + " waiting").toList(),
                () -> clients.stream().allMatch(client ->
                        client.isSyncedAt(edits) || !client.violations().isEmpty()));
        assertEquals(edits, log.headSeq(documentId));
        var stored = new DocumentLoader(log).load(documentId, ReplicaId.random()).replica();
        for (ScriptedClient client : clients) {
            assertEquals(List.of(), client.violations());
            assertEquals(stored.elements(), client.elements());
        }
    }
}
