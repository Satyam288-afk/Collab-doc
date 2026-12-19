package collab.server.log;

import static collab.server.log.TestDatabase.append;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CompactorTest {

    private final HikariDataSource dataSource = TestDatabase.connect();
    private final OperationLog log = new OperationLog(dataSource);
    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    private final UUID document = UUID.randomUUID();
    /** Receives everything appended, in log order: the state any correct load must reproduce. */
    private final Replica reference = new Replica(ReplicaId.random());

    @BeforeEach
    void createDocument() {
        log.createDocument(document, "Test");
    }

    @AfterEach
    void close() {
        dataSource.close();
    }

    private void write(Typist typist, int count) {
        typist.catchUp(log, document);
        for (LoggedOperation logged : append(log, document, typist.editAtRandom(count)).appended()) {
            reference.receive(logged.operation().operation());
        }
    }

    private List<Long> snapshotPositions() {
        return log.snapshots(document).stream().map(Snapshot::upToSeq).toList();
    }

    private long rows() {
        return jdbc.queryForObject(
                "SELECT count(*) FROM operations WHERE doc_id = ?", Long.class, document);
    }

    private void assertLoadsLikeReference() {
        DocumentLoader.LoadedDocument loaded = new DocumentLoader(log).load(document, ReplicaId.random());
        assertEquals(log.headSeq(document), loaded.seq());
        assertEquals(reference.elements(), loaded.replica().elements());
    }

    @Test
    void keepsTwoSnapshotsAndDeletesOnlyWhatTheOlderOneCovers() {
        Compactor compactor = new Compactor(log, 100, 30);
        Typist typist = new Typist(1);
        write(typist, 99);
        assertFalse(compactor.compact(document));
        write(typist, 1);
        assertTrue(compactor.compact(document));
        assertEquals(List.of(100L), snapshotPositions());
        assertEquals(0, log.floor(document));

        write(typist, 150);
        assertTrue(compactor.compact(document));
        assertEquals(List.of(250L, 100L), snapshotPositions());
        assertEquals(100, log.floor(document));
        assertEquals(150, rows());

        write(typist, 100);
        assertTrue(compactor.compact(document));
        assertEquals(List.of(350L, 250L), snapshotPositions());
        assertEquals(250, log.floor(document));
        assertLoadsLikeReference();

        assertThrows(LogTruncatedException.class, () -> log.readAfter(document, 0, 10));
        assertThrows(LogTruncatedException.class, () -> log.readAfter(document, 249, 10));
        assertEquals(251, log.readAfter(document, 250, 10).get(0).serverSeq());
    }

    @Test
    void documentsAreDueOnceTheyHaveGrownByExactlyTheInterval() {
        Compactor compactor = new Compactor(log, 40, 0);
        Typist typist = new Typist(10);
        write(typist, 39);
        compactor.compactDue(10);
        assertEquals(List.of(), snapshotPositions());
        write(typist, 1);
        compactor.compactDue(10);
        assertEquals(List.of(40L), snapshotPositions());
    }

    @Test
    void keepsTheRecentTailEvenIfSnapshotsAreClose() {
        Compactor compactor = new Compactor(log, 10, 30);
        Typist typist = new Typist(2);
        for (int i = 0; i < 5; i++) {
            write(typist, 10);
            compactor.compact(document);
        }
        assertEquals(20, log.floor(document));
        assertEquals(30, rows());
    }

    @Test
    void randomHistoriesLoadTheSameAfterAnyCompaction() {
        Random random = new Random(3);
        Compactor compactor = new Compactor(log, 20, 5);
        List<Typist> typists = List.of(new Typist(4), new Typist(5), new Typist(6));
        for (int round = 0; round < 60; round++) {
            write(typists.get(random.nextInt(3)), 1 + random.nextInt(15));
            if (random.nextInt(3) == 0) {
                compactor.compact(document);
                assertLoadsLikeReference();
            }
        }
        assertTrue(log.floor(document) > 0);
        assertLoadsLikeReference();
    }

    @Test
    void aDamagedNewestSnapshotIsReplacedByTheOlderOne() {
        Compactor compactor = new Compactor(log, 50, 0);
        Typist typist = new Typist(7);
        for (int i = 0; i < 3; i++) {
            write(typist, 50);
            compactor.compact(document);
        }
        assertEquals(List.of(150L, 100L), snapshotPositions());
        jdbc.update("""
                UPDATE snapshots SET state = overlay(state PLACING '\\x00'::bytea FROM 10)
                WHERE doc_id = ? AND up_to_seq = 150
                """, document);
        assertLoadsLikeReference();
        assertEquals(100, new DocumentLoader(log).newestReadableSnapshot(document).upToSeq());

        jdbc.update("UPDATE snapshots SET state = '\\x00'::bytea WHERE doc_id = ?", document);
        assertThrows(CorruptLogException.class,
                () -> new DocumentLoader(log).load(document, ReplicaId.random()));
        assertThrows(CorruptLogException.class,
                () -> new DocumentLoader(log).newestReadableSnapshot(document));
    }

    @Test
    void resendingAfterTruncationIsStillRecognised() {
        Compactor compactor = new Compactor(log, 10, 0);
        Typist typist = new Typist(8);
        List<ClientOperation> edits = typist.editAtRandom(30);
        append(log, document, edits);
        compactor.compact(document);
        append(log, document, typist.editAtRandom(10));
        compactor.compact(document);
        assertEquals(30, log.floor(document));

        AppendResult resent = append(log, document, edits);
        assertEquals(List.of(), resent.appended());
        assertEquals(40L, resent.progress().get(typist.replica.id()));
    }

    /** Readers fall back to a snapshot whenever rows disappear under them. */
    @Test
    void compactionRacesWithWritersAndReadersWithoutLosingAnything() throws Exception {
        Compactor compactor = new Compactor(log, 25, 10);
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService threads = Executors.newFixedThreadPool(4);
        List<Future<?>> tasks = new ArrayList<>();
        Typist typist = new Typist(9);
        tasks.add(threads.submit(() -> {
            for (int i = 0; i < 80; i++) {
                write(typist, 5);
            }
            running.set(false);
        }));
        for (int i = 0; i < 2; i++) {
            tasks.add(threads.submit(() -> {
                while (running.get()) {
                    compactor.compact(document);
                }
            }));
        }
        tasks.add(threads.submit(() -> {
            while (running.get()) {
                new DocumentLoader(log).load(document, ReplicaId.random());
            }
        }));
        for (Future<?> task : tasks) {
            task.get(60, TimeUnit.SECONDS);
        }
        threads.shutdown();
        assertTrue(log.floor(document) > 0);
        assertLoadsLikeReference();
    }
}
