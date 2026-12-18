package collab.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Delete;
import collab.crdt.ElementId;
import collab.crdt.IdRange;
import collab.server.log.TestDatabase;
import collab.server.session.DocumentSessions;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Timeout(90)
class CollaborationTest {

    private static ConfigurableApplicationContext application;
    private static HikariDataSource pool;

    private final UUID document = Backend.createDocument(pool);
    private final List<ScriptedClient> clients = new ArrayList<>();

    @BeforeAll
    static void startServer() {
        application = Backend.start(TestDatabase.shared(), "--collab.max-unread-chars=200000");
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
                Backend.TOKENS.issue(document), clients.size()).start();
        clients.add(client);
        return client;
    }

    private void awaitReady() throws InterruptedException {
        Backend.await("all clients are ready",
                () -> clients.stream().allMatch(ScriptedClient::isReady));
    }

    @Test
    void editsAppearForOthersAndConcurrentOnesConverge() throws Exception {
        ScriptedClient alice = client();
        ScriptedClient bob = client();
        awaitReady();
        alice.insert(0, "Hi");
        Backend.await("bob sees it", () -> bob.text().equals("Hi"));
        alice.insert(2, "!");
        bob.insert(2, "?");
        Backend.assertConverged(pool, document, clients);
        assertTrue(List.of("Hi?!", "Hi!?").contains(alice.text()), alice.text());
    }

    /** The long texts make multi-byte characters fall across the server's internal buffers. */
    @ParameterizedTest
    @ValueSource(strings = {"\u00e9", "\u0939\u093f\u0928\u094d\u0926\u0940", "\uD83D\uDC4B", "a\uD83D\uDC4B\u20ac\u00e9"})
    void textInAnyScriptArrivesIntact(String text) throws Exception {
        ScriptedClient alice = client();
        ScriptedClient bob = client();
        awaitReady();
        alice.insert(0, text);
        alice.insert(0, "x" + text.repeat(30_000 / text.length()));
        Backend.assertConverged(pool, document, clients);
        assertEquals("x" + text.repeat(30_000 / text.length()) + text, bob.text());
    }

    @Test
    void latecomerReceivesALongHistory() throws Exception {
        ScriptedClient alice = client();
        for (int i = 0; i < 1_300; i++) {
            alice.editAtRandom();
        }
        Backend.assertConverged(pool, document, clients);
        client();
        Backend.assertConverged(pool, document, clients);
    }

    @Test
    void manyEditorsWithUnreliableConnectionsConverge() throws Exception {
        Random random = new Random(1);
        IntStream.range(0, 20).forEach(i -> client());
        for (int i = 0; i < 3_000; i++) {
            ScriptedClient client = clients.get(random.nextInt(clients.size()));
            client.editAtRandom();
            if (random.nextInt(50) == 0) {
                client.dropConnection();
            }
            if (i % 10 == 0) {
                TimeUnit.MILLISECONDS.sleep(1);
            }
        }
        Backend.assertConverged(pool, document, clients);
        assertTrue(clients.stream().mapToInt(client -> client.closeCodes().size()).sum() >= 20);
    }

    @Test
    void offlineEditsAreMergedOnReconnection() throws Exception {
        ScriptedClient alice = client();
        awaitReady();
        alice.insert(0, "shared");
        Backend.assertConverged(pool, document, clients);

        ScriptedClient offline = new ScriptedClient(
                () -> Backend.port(application), Backend.TOKENS.issue(document), 99);
        for (int i = 0; i < 250; i++) {
            offline.editAtRandom();
            alice.editAtRandom();
        }
        assertEquals(250, offline.waiting());
        clients.add(offline.start());
        Backend.assertConverged(pool, document, clients);
    }

    /**
     * Nothing tells an instance about the other's edits yet, so each learns of them only when it
     * writes or when a client joins. Storing must still be correct in between.
     */
    @Test
    void twoInstancesShareOneLog() throws Exception {
        try (ConfigurableApplicationContext second = Backend.start(TestDatabase.shared())) {
            for (int i = 0; i < 6; i++) {
                ConfigurableApplicationContext server = i % 2 == 0 ? application : second;
                clients.add(new ScriptedClient(() -> Backend.port(server),
                        Backend.TOKENS.issue(document), i).start());
            }
            awaitReady();
            for (int i = 0; i < 300; i++) {
                clients.forEach(ScriptedClient::editAtRandom);
                TimeUnit.MILLISECONDS.sleep(2);
            }
            Backend.await("every edit is stored",
                    () -> clients.stream().allMatch(client -> client.waiting() == 0));
            clients.forEach(ScriptedClient::dropConnection);
            Backend.assertConverged(pool, document, clients);
            clients.forEach(ScriptedClient::stop);
        }
    }

    @Test
    void sessionsAreReleasedWhenEveryoneHasLeft() throws Exception {
        DocumentSessions sessions = application.getBean(DocumentSessions.class);
        Backend.await("earlier tests have left", () -> sessions.openCount() == 0);
        ScriptedClient alice = client();
        awaitReady();
        assertEquals(1, sessions.openCount());
        alice.stop();
        Backend.await("the session is released", () -> sessions.openCount() == 0);
        for (int i = 0; i < 200; i++) {
            RawSocket hasty = RawSocket.connect(Backend.port(application), text -> { }, code -> { });
            hasty.send("{\"type\":\"hello\",\"protocol\":1,\"cursor\":0,\"token\":\""
                    + Backend.TOKENS.issue(document) + "\"}");
            TimeUnit.MICROSECONDS.sleep(i * 20L);
            hasty.abort();
        }
        Backend.await("no hasty visitor is left behind", () -> sessions.openCount() == 0);
    }

    /**
     * The operating system buffers data for a client that does not read: up to about 10 MB on Linux
     * with default settings. Only beyond that does the server notice, so this sends about 20 MB.
     * Deleting the same characters again creates that traffic without growing the document.
     */
    @Test
    void clientThatStopsReadingIsDroppedWithoutDelayingOthers() throws Exception {
        BlockingQueue<Integer> closed = new LinkedBlockingQueue<>();
        AtomicLong received = new AtomicLong();
        RawSocket stuck = RawSocket.connect(Backend.port(application),
                text -> received.addAndGet(text.length()), closed::add, false);
        stuck.send("{\"type\":\"hello\",\"protocol\":1,\"cursor\":0,\"token\":\""
                + Backend.TOKENS.issue(document) + "\"}");
        ScriptedClient alice = client();
        ScriptedClient bob = client();
        awaitReady();
        TimeUnit.MILLISECONDS.sleep(300);

        ElementId first = alice.insert(0, "x".repeat(10_000)).start();
        Delete everySecond = new Delete(IntStream.range(0, 4_000)
                .mapToObj(i -> new IdRange(first.plus(2L * i), 1))
                .toList());
        int deletes = 500;
        long sent = (long) deletes * everySecond.targets().size() * "[1000,0,1],".length();
        long slowest = 0;
        for (int i = 1; i <= deletes; i++) {
            long start = System.nanoTime();
            alice.submit(everySecond);
            long expected = i + 1;
            Backend.await("bob receives it", () -> bob.isSyncedAt(expected));
            slowest = Math.max(slowest, System.nanoTime() - start);
        }
        assertTrue(slowest < TimeUnit.SECONDS.toNanos(2),
                "slowest delivery took " + TimeUnit.NANOSECONDS.toMillis(slowest) + " ms");

        stuck.startReading();
        assertNotNull(closed.poll(20, TimeUnit.SECONDS),
                () -> "never dropped; received " + received + " of about " + sent + " characters");
        assertTrue(received.get() < sent, "it received everything");
    }

    @Test
    void databaseStallIsRetriedAndLosesNothing() throws Exception {
        try (PostgreSQLContainer database = TestDatabase.start();
                HikariDataSource own = TestDatabase.connect(database, database.getJdbcUrl());
                ConfigurableApplicationContext server = Backend.start(database,
                        "--spring.datasource.hikari.data-source-properties.socketTimeout=2",
                        "--spring.datasource.hikari.connection-timeout=1000")) {
            UUID other = Backend.createDocument(own);
            for (int i = 0; i < 3; i++) {
                clients.add(new ScriptedClient(
                        () -> Backend.port(server), Backend.TOKENS.issue(other), i).start());
            }
            awaitReady();
            var docker = database.getDockerClient();
            docker.pauseContainerCmd(database.getContainerId()).exec();
            for (int i = 0; i < 100; i++) {
                clients.forEach(ScriptedClient::editAtRandom);
                TimeUnit.MILLISECONDS.sleep(40);
            }
            clients.forEach(client -> assertEquals(100, client.waiting()));
            docker.unpauseContainerCmd(database.getContainerId()).exec();
            Backend.assertConverged(own, other, clients);
            assertTrue(clients.stream().allMatch(client -> client.closeCodes().contains(1013)));
            clients.forEach(ScriptedClient::stop);
        }
    }
}
