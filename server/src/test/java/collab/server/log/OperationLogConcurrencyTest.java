package collab.server.log;

import static collab.server.log.TestDatabase.append;
import static org.junit.jupiter.api.Assertions.assertEquals;

import collab.crdt.ReplicaId;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Two OperationLogs with separate connection pools stand in for two application instances. */
@Timeout(60)
class OperationLogConcurrencyTest {

    private static final int WRITERS = 8;

    private final HikariDataSource firstPool = TestDatabase.connect();
    private final HikariDataSource secondPool = TestDatabase.connect();
    private final List<OperationLog> instances =
            List.of(new OperationLog(firstPool), new OperationLog(secondPool));
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final UUID document = UUID.randomUUID();

    @BeforeEach
    void createDocument() {
        instances.get(0).createDocument(document, "Test");
    }

    @AfterEach
    void close() {
        threads.shutdownNow();
        firstPool.close();
        secondPool.close();
    }

    private OperationLog instance(int number) {
        return instances.get(number % instances.size());
    }

    @RepeatedTest(3)
    void parallelWritersGiveEveryReaderTheSameCompleteLog() throws Exception {
        int batches = 60;
        int batchSize = 3;
        int total = WRITERS * batches * batchSize;
        List<Typist> typists = new ArrayList<>();
        List<Future<Void>> writers = new ArrayList<>();
        List<Future<List<LoggedOperation>>> readers = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            OperationLog log = instance(r);
            readers.add(threads.submit(() -> tail(log, total)));
        }
        for (int w = 0; w < WRITERS; w++) {
            Typist typist = new Typist(w);
            OperationLog log = instance(w);
            typists.add(typist);
            writers.add(threads.submit((Callable<Void>) () -> {
                for (int i = 0; i < batches; i++) {
                    append(log, document, typist.editAtRandom(batchSize));
                    if (i % 5 == 0) {
                        typist.catchUp(log, document);
                    }
                }
                return null;
            }));
        }
        for (Future<Void> writer : writers) {
            writer.get();
        }
        List<LoggedOperation> stored = instance(0).readAfter(document, 0, total + 1);
        assertEquals(total, stored.size());
        for (Future<List<LoggedOperation>> reader : readers) {
            assertEquals(stored, reader.get(10, TimeUnit.SECONDS));
        }
        assertEachReplicaIsCompleteAndInOrder(stored, batches * batchSize);

        ReplicaId fresh = ReplicaId.random();
        var loaded = new DocumentLoader(instance(1)).load(document, fresh).replica().elements();
        for (Typist typist : typists) {
            typist.catchUp(instance(0), document);
            assertEquals(loaded, typist.replica.elements());
        }
    }

    /** Follows the log the way an instance does, trusting that nothing appears behind its cursor. */
    private List<LoggedOperation> tail(OperationLog log, int total) throws InterruptedException {
        List<LoggedOperation> seen = new ArrayList<>();
        while (seen.size() < total) {
            seen.addAll(log.readAfter(document, seen.size(), 50));
            TimeUnit.MICROSECONDS.sleep(ThreadLocalRandom.current().nextInt(500));
        }
        return seen;
    }

    private static void assertEachReplicaIsCompleteAndInOrder(
            List<LoggedOperation> stored, int perReplica) {
        stored.stream().map(logged -> logged.operation().replica()).distinct().forEach(replica ->
                assertEquals(
                        LongStream.rangeClosed(1, perReplica).boxed().toList(),
                        stored.stream()
                                .map(LoggedOperation::operation)
                                .filter(operation -> operation.replica().equals(replica))
                                .map(ClientOperation::clientSeq)
                                .toList()));
    }

    /** For example, two tabs resending the same saved edits after a reconnect. */
    @Test
    void simultaneousResendsOfTheSameEditsAreStoredOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            List<ClientOperation> edits = new Typist(1_000 + round).editAtRandom(5);
            List<Callable<Integer>> resends = new ArrayList<>();
            for (int i = 0; i < WRITERS; i++) {
                OperationLog log = instance(i);
                resends.add(() -> append(log, document, edits).appended().size());
            }
            int stored = 0;
            for (Future<Integer> resend : threads.invokeAll(resends)) {
                stored += resend.get();
            }
            assertEquals(5, stored);
            assertEquals(5L * (round + 1), instance(0).headSeq(document));
        }
    }
}
