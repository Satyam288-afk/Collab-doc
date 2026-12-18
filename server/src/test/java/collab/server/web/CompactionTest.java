package collab.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.server.log.OperationLog;
import collab.server.log.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ConfigurableApplicationContext;

/** A server that compacts every 100 operations, while clients edit, leave and come back. */
@Timeout(120)
class CompactionTest {

    private static ConfigurableApplicationContext application;
    private static HikariDataSource pool;

    private final UUID document = Backend.createDocument(pool);
    private final OperationLog log = new OperationLog(pool);
    private final List<ScriptedClient> clients = new ArrayList<>();

    @BeforeAll
    static void startServer() {
        application = Backend.start(TestDatabase.shared(), "--collab.snapshot-every=100",
                "--collab.retained-operations=20", "--collab.compaction-interval=50ms");
        pool = TestDatabase.connect();
    }

    @AfterAll
    static void stopServer() {
        application.close();
        pool.close();
    }

    @AfterEach
    void stopClients() {
        clients.forEach(ScriptedClient::stop);
    }

    private ScriptedClient client() {
        ScriptedClient client = new ScriptedClient(() -> Backend.port(application),
                Backend.TOKENS.issue(document), clients.size());
        clients.add(client);
        return client;
    }

    private void awaitFloor(long floor) throws InterruptedException {
        Backend.await("the log is truncated past " + floor, () -> log.floor(document) > floor);
    }

    @Test
    void offlineEditsMergeAfterTheirBaseWasCompactedAway() throws Exception {
        ScriptedClient alice = client().start();
        ScriptedClient offline = client().start();
        Backend.await("both are ready", () -> alice.isReady() && offline.isReady());
        for (int i = 0; i < 30; i++) {
            alice.editAtRandom();
        }
        Backend.await("the offline client has everything so far", () -> offline.isSyncedAt(30));
        offline.stop();

        ScriptedClient comeback = client();
        for (int i = 0; i < 40; i++) {
            comeback.editAtRandom();
        }
        for (int i = 0; i < 400; i++) {
            alice.editAtRandom();
            if (i % 50 == 0) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
        }
        awaitFloor(30);
        comeback.start();
        clients.remove(offline);
        Backend.assertConverged(pool, document, clients);
        assertTrue(comeback.violations().isEmpty(), comeback.violations().toString());
    }

    @Test
    void editorsWhoDropConnectionsConvergeWhileTheLogIsCompacted() throws Exception {
        for (int i = 0; i < 8; i++) {
            client().start();
        }
        Backend.await("all are ready", () -> clients.stream().allMatch(ScriptedClient::isReady));
        for (int round = 0; round < 150; round++) {
            clients.forEach(ScriptedClient::editAtRandom);
            if (round % 20 == 0) {
                clients.get(round % clients.size()).dropConnection();
            }
            TimeUnit.MILLISECONDS.sleep(2);
        }
        Backend.assertConverged(pool, document, clients);
        awaitFloor(500);

        ScriptedClient newcomer = client().start();
        Backend.assertConverged(pool, document, clients);
        assertEquals(List.of(), newcomer.violations());
    }
}
