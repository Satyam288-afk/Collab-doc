package collab.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.ReplicaId;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Timeout(120)
class OperationLogFailureTest {

    private final UUID document = UUID.randomUUID();
    private final Typist alice = new Typist(1);

    /** The commit reaches the database but the reply does not reach us. */
    @Test
    void retryAfterALostCommitReplyDoesNotDuplicate() {
        try (HikariDataSource pool = TestDatabase.connect()) {
            OperationLog healthy = new OperationLog(pool);
            OperationLog losesReply = new OperationLog(commitThenFail(pool));
            healthy.createDocument(document, "Test");
            List<ClientOperation> edits = alice.editAtRandom(3);

            assertThrows(RuntimeException.class, () -> losesReply.append(document, edits));

            AppendResult retry = healthy.append(document, edits);
            assertEquals(List.of(), retry.appended());
            assertEquals(Map.of(alice.replica.id(), 3L), retry.progress());
            assertEquals(3, healthy.headSeq(document));
        }
    }

    private static DataSource commitThenFail(DataSource target) {
        return new DelegatingDataSource(target) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                        (proxy, method, arguments) -> {
                            try {
                                Object result = method.invoke(real, arguments);
                                if (method.getName().equals("commit")) {
                                    throw new SQLException("connection lost", "08006");
                                }
                                return result;
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }

    @Test
    void writerThatDiesBeforeCommitLeavesNoTraceAndNoGap() throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try (HikariDataSource pool = TestDatabase.connect()) {
            OperationLog log = new OperationLog(pool);
            log.createDocument(document, "Test");

            Connection dying = pool.getConnection();
            dying.setAutoCommit(false);
            try (var statement = dying.prepareStatement(
                    "UPDATE documents SET head_seq = head_seq + 10 WHERE id = ?")) {
                statement.setObject(1, document);
                assertEquals(1, statement.executeUpdate());
            }
            Future<AppendResult> waiting =
                    thread.submit(() -> log.append(document, List.of(alice.type("a"))));
            assertThrows(TimeoutException.class, () -> waiting.get(300, TimeUnit.MILLISECONDS));

            dying.unwrap(Connection.class).abort(Runnable::run);
            assertEquals(1, waiting.get(10, TimeUnit.SECONDS).appended().get(0).serverSeq());
        } finally {
            thread.shutdownNow();
        }
    }

    /**
     * Kills the database process while clients write. This covers a process crash; it cannot show
     * what a power failure would do, because the operating system keeps its cache.
     */
    @Test
    void everyAcknowledgedOperationSurvivesADatabaseCrash() throws Exception {
        int writers = 4;
        ExecutorService threads = Executors.newFixedThreadPool(writers);
        try (PostgreSQLContainer database = TestDatabase.start()) {
            List<Typist> typists = new ArrayList<>();
            List<List<ClientOperation>> outboxes = new ArrayList<>();
            List<Future<Long>> acknowledged = new ArrayList<>();
            AtomicInteger total = new AtomicInteger();
            try (HikariDataSource pool = TestDatabase.connect(database, database.getJdbcUrl())) {
                OperationLog log = new OperationLog(pool);
                log.createDocument(document, "Test");
                for (int i = 0; i < writers; i++) {
                    Typist typist = new Typist(i);
                    List<ClientOperation> outbox = new ArrayList<>();
                    typists.add(typist);
                    outboxes.add(outbox);
                    acknowledged.add(threads.submit(
                            () -> writeUntilFailure(log, typist, outbox, total)));
                }
                while (total.get() < 200) {
                    TimeUnit.MILLISECONDS.sleep(5);
                }
                database.getDockerClient().killContainerCmd(database.getContainerId()).exec();
                for (Future<Long> writer : acknowledged) {
                    writer.get(60, TimeUnit.SECONDS);
                }
            }
            database.getDockerClient().startContainerCmd(database.getContainerId()).exec();

            try (HikariDataSource pool = connectAfterRestart(database)) {
                OperationLog log = new OperationLog(pool);
                Map<ReplicaId, Long> stored = log.append(document,
                        outboxes.stream().map(outbox -> outbox.get(0)).toList()).progress();
                for (int i = 0; i < writers; i++) {
                    long survived = stored.get(typists.get(i).replica.id());
                    assertTrue(survived >= acknowledged.get(i).get(),
                            "acknowledged " + acknowledged.get(i).get() + ", stored " + survived);
                    log.append(document, outboxes.get(i));
                }
                long expected = outboxes.stream().mapToLong(List::size).sum();
                var loaded = new DocumentLoader(log).load(document, ReplicaId.random());
                assertEquals(expected, loaded.seq());
                for (Typist typist : typists) {
                    typist.catchUp(log, document);
                    assertEquals(loaded.replica().elements(), typist.replica.elements());
                }
            }
        } finally {
            threads.shutdownNow();
        }
    }

    /** Returns the highest clientSeq that was acknowledged. Every edit made stays in the outbox. */
    private long writeUntilFailure(
            OperationLog log, Typist typist, List<ClientOperation> outbox, AtomicInteger total) {
        long acknowledged = 0;
        while (true) {
            List<ClientOperation> edits = typist.editAtRandom(2);
            outbox.addAll(edits);
            try {
                acknowledged = log.append(document, edits).progress().get(typist.replica.id());
            } catch (RuntimeException databaseGone) {
                assertFalse(outbox.isEmpty());
                return acknowledged;
            }
            total.addAndGet(edits.size());
        }
    }

    /** Docker may publish a different host port after a restart, so it is looked up again. */
    private static HikariDataSource connectAfterRestart(PostgreSQLContainer database)
            throws InterruptedException {
        for (int attempt = 0; attempt < 60; attempt++) {
            TimeUnit.MILLISECONDS.sleep(500);
            var bindings = database.getDockerClient()
                    .inspectContainerCmd(database.getContainerId()).exec()
                    .getNetworkSettings().getPorts().getBindings().values();
            for (var binding : bindings) {
                if (binding == null || binding.length == 0) {
                    continue;
                }
                String url = "jdbc:postgresql://" + database.getHost() + ":"
                        + binding[0].getHostPortSpec() + "/" + database.getDatabaseName();
                try {
                    return TestDatabase.connect(database, url);
                } catch (RuntimeException notReadyYet) {
                    continue;
                }
            }
        }
        throw new IllegalStateException("database did not come back");
    }
}
