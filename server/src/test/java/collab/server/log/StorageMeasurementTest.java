package collab.server.log;

import static collab.server.log.TestDatabase.append;

import collab.crdt.Operation;
import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Measures how much compaction saves on a recorded workload, as defined in section 6.5 of
 * docs/ARCHITECTURE.md. Uses a database of its own, so that nothing else is counted.
 *
 * <pre>./mvnw -pl server -am verify -DexcludedGroups= -Dgroups=measurement -Dtest=StorageMeasurementTest -Dsurefire.failIfNoSpecifiedTests=false</pre>
 */
@Tag("measurement")
class StorageMeasurementTest {

    private static final String ALPHABET = "etaoinshrdlucmfwypvbgkqjxz   ,.";

    /**
     * One person in one page load. Mostly typing at the cursor, sometimes deleting backwards,
     * moving the cursor or deleting a selection. Every keystroke is one operation, as in the browser.
     * Everything, replica IDs included, follows from the seed, so a second run repeats it exactly.
     */
    private static final class Writer {
        private final Random random;
        private Replica replica;
        private long clientSeq;
        private long cursor;
        private int position;

        Writer(long seed) {
            this.random = new Random(seed);
            this.replica = new Replica(nextReplicaId());
        }

        private ReplicaId nextReplicaId() {
            return new ReplicaId(new UUID(random.nextLong(), random.nextLong()));
        }

        /** A new page load: a new replica that starts from the current document. */
        void reload(OperationLog log, UUID documentId) {
            replica = new DocumentLoader(log).load(documentId, nextReplicaId()).replica();
            clientSeq = 0;
            cursor = log.headSeq(documentId);
            position = random.nextInt(replica.length() + 1);
        }

        /** Restores from the snapshot under the same ID, which changes nothing about what follows. */
        void catchUp(OperationLog log, UUID documentId) {
            try {
                for (LoggedOperation logged : log.readAfter(documentId, cursor, 10_000)) {
                    replica.receive(logged.operation().operation());
                    cursor = logged.serverSeq();
                }
            } catch (LogTruncatedException e) {
                DocumentLoader.LoadedDocument loaded =
                        new DocumentLoader(log).load(documentId, replica.id());
                replica = loaded.replica();
                cursor = loaded.seq();
            }
            position = Math.min(position, replica.length());
        }

        ClientOperation keystroke() {
            int choice = random.nextInt(100);
            Operation operation;
            if (choice < 10 && position > 0) {
                operation = replica.deleteLocal(--position, 1);
            } else if (choice < 11 && replica.length() > 60) {
                int from = random.nextInt(replica.length() - 50);
                operation = replica.deleteLocal(from, 5 + random.nextInt(45));
                position = from;
            } else {
                if (choice < 15) {
                    position = random.nextInt(replica.length() + 1);
                }
                char typed = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
                operation = replica.insertLocal(position++, String.valueOf(typed));
            }
            return new ClientOperation(replica.id(), ++clientSeq, operation);
        }
    }

    private record Sizes(long operations, long snapshots, long progress) {
        long total() {
            return operations + snapshots + progress;
        }
    }

    /**
     * Writes the workload, compacting along the way if {@code compactor} is not null, and returns
     * the final text, so that two runs can be shown to be identical.
     */
    private static String write(OperationLog log, UUID documentId, int operations, Compactor compactor) {
        log.createDocument(documentId, "Measured");
        Random random = new Random(42);
        List<Writer> writers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            writers.add(new Writer(i));
        }
        List<ClientOperation> batch = new ArrayList<>();
        Writer writer = writers.get(0);
        for (int done = 0; done < operations; done++) {
            if (done % 20 == 0) {
                append(log, documentId, batch);
                batch.clear();
                writer = writers.get(random.nextInt(writers.size()));
                if (random.nextInt(15) == 0) {
                    writer.reload(log, documentId);
                } else {
                    writer.catchUp(log, documentId);
                }
            }
            batch.add(writer.keystroke());
            if (compactor != null && done % 1_000 == 0) {
                // Production compacts every 30 seconds; at typing speed that is about this often.
                compactor.compactDue(1);
            }
        }
        append(log, documentId, batch);
        if (compactor != null) {
            compactor.compactDue(1);
        }
        return new DocumentLoader(log).load(documentId, ReplicaId.random()).replica().text();
    }

    @ParameterizedTest(name = "{0} operations, snapshot every {1}, keep {2}")
    @CsvSource({"20000, 1000, 1000", "100000, 1000, 1000", "100000, 1000, 100"})
    void measure(int operations, long snapshotEvery, long retained) {
        PostgreSQLContainer database = TestDatabase.start();
        try (HikariDataSource pool = TestDatabase.connect(database, database.getJdbcUrl())) {
            OperationLog log = new OperationLog(pool);
            JdbcTemplate jdbc = new JdbcTemplate(pool);
            UUID documentId = new UUID(1, 1);

            String uncompacted = write(log, documentId, operations, null);
            long replicas = jdbc.queryForObject("SELECT count(*) FROM replica_progress", Long.class);
            jdbc.execute("VACUUM ANALYZE");
            Sizes full = measure(jdbc);

            jdbc.execute("TRUNCATE operations, replica_progress, snapshots, documents");
            jdbc.execute("VACUUM FULL");
            String compactedText = write(log, documentId, operations,
                    new Compactor(log, snapshotEvery, retained));
            if (!compactedText.equals(uncompacted)) {
                throw new AssertionError("the two runs differ, so their sizes cannot be compared");
            }
            jdbc.execute("VACUUM ANALYZE");
            Sizes reusable = measure(jdbc);
            jdbc.execute("VACUUM FULL");
            Sizes compacted = measure(jdbc);

            System.out.printf("%n%,d operations from %d replicas, %,d visible characters%n",
                    operations, replicas, compactedText.length());
            System.out.printf("snapshot every %d, keep %d; floor %,d, rows kept %,d%n",
                    snapshotEvery, retained, log.floor(documentId),
                    jdbc.queryForObject("SELECT count(*) FROM operations", Long.class));
            print("full log", full, full);
            print("compacted, plain VACUUM", reusable, full);
            print("compacted, VACUUM FULL", compacted, full);
        } finally {
            database.stop();
        }
    }

    /** Includes indexes and TOAST. */
    private static Sizes measure(JdbcTemplate jdbc) {
        return new Sizes(
                jdbc.queryForObject("SELECT pg_total_relation_size('operations')", Long.class),
                jdbc.queryForObject("SELECT pg_total_relation_size('snapshots')", Long.class),
                jdbc.queryForObject("SELECT pg_total_relation_size('replica_progress')", Long.class));
    }

    private static void print(String label, Sizes sizes, Sizes full) {
        System.out.printf("%-26s log %,11d  snapshots %,9d  progress %,8d  total %,11d  reduction %5.1f%%%n",
                label, sizes.operations(), sizes.snapshots(), sizes.progress(), sizes.total(),
                100.0 * (1 - (double) sizes.total() / full.total()));
    }
}
