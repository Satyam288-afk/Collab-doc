package collab.server.log;

import static collab.server.log.TestDatabase.ADMIT_ALL;
import static collab.server.log.TestDatabase.append;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Delete;
import collab.crdt.ElementId;
import collab.crdt.IdRange;
import collab.crdt.Insert;
import collab.crdt.ReplicaId;
import collab.server.log.OperationLog.Admission;
import collab.server.log.OperationLog.Submitted;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;

class OperationLogTest {

    private final HikariDataSource dataSource = TestDatabase.connect();
    private final OperationLog log = new OperationLog(dataSource);
    private final UUID document = UUID.randomUUID();
    private final Typist alice = new Typist(1);
    private final Typist bob = new Typist(2);

    @BeforeEach
    void createDocument() {
        log.createDocument(document, "Test");
    }

    @AfterEach
    void close() {
        dataSource.close();
    }

    private static List<Long> seqs(List<LoggedOperation> operations) {
        return operations.stream().map(LoggedOperation::serverSeq).toList();
    }

    private static List<Long> range(long from, long to) {
        return LongStream.rangeClosed(from, to).boxed().toList();
    }

    private ReplicaId id(Typist typist) {
        return typist.replica.id();
    }

    @Test
    void storesOperationsInOrderAndReadsThemBack() {
        List<ClientOperation> edits = alice.editAtRandom(10);
        assertEquals(range(1, 4), seqs(append(log, document, edits.subList(0, 4)).appended()));
        assertEquals(range(5, 10), seqs(append(log, document, edits.subList(4, 10)).appended()));

        assertEquals(10, log.headSeq(document));
        assertEquals(edits, log.readAfter(document, 0, 100).stream()
                .map(LoggedOperation::operation).toList());
        assertEquals(range(4, 6), seqs(log.readAfter(document, 3, 3)));
        assertEquals(List.of(), log.readAfter(document, 10, 100));
    }

    @Test
    void resentOperationsAreConfirmedButNotStoredAgain() {
        List<ClientOperation> edits = alice.editAtRandom(5);
        append(log, document, edits.subList(0, 3));

        AppendResult overlap = append(log, document, edits);
        assertEquals(edits.subList(3, 5), overlap.appended().stream()
                .map(LoggedOperation::operation).toList());
        assertEquals(Map.of(id(alice), 5L), overlap.progress());

        AppendResult repeat = append(log, document, edits);
        assertEquals(List.of(), repeat.appended());
        assertEquals(Map.of(id(alice), 5L), repeat.progress());
        assertEquals(5, log.headSeq(document));
    }

    @Test
    void operationsAfterAGapAreRefusedWithoutAffectingOthers() {
        List<ClientOperation> edits = alice.editAtRandom(3);
        ClientOperation fromBob = bob.type("b");

        AppendResult result =
                append(log, document, List.of(edits.get(0), edits.get(2), fromBob));
        assertEquals(List.of(new LoggedOperation(1, edits.get(0)), new LoggedOperation(2, fromBob)),
                result.appended());
        assertEquals(Map.of(id(alice), 1L, id(bob), 1L), result.progress());

        assertEquals(range(3, 4), seqs(append(log, document, edits).appended()));
    }

    @Test
    void sameOperationTwiceInOneBatchIsStoredOnce() {
        ClientOperation edit = alice.type("a");
        assertEquals(range(1, 1), seqs(append(log, document, List.of(edit, edit)).appended()));
    }

    @Test
    void documentsAreIndependent() {
        UUID other = UUID.randomUUID();
        log.createDocument(other, "Other");
        ClientOperation edit = alice.type("a");
        append(log, document, List.of(edit));
        assertEquals(range(1, 1), seqs(append(log, other, List.of(edit)).appended()));
    }

    @Test
    void emptyBatchAndUnknownDocument() {
        assertEquals(List.of(), append(log, document, List.of()).appended());
        UUID unknown = UUID.randomUUID();
        List<ClientOperation> edit = List.of(alice.type("a"));
        assertThrows(DocumentNotFoundException.class, () -> append(log, unknown, edit));
        assertThrows(DocumentNotFoundException.class, () -> log.headSeq(unknown));
    }

    @Test
    void replicaBelongsToTheFirstUserWhoWroteWithIt() {
        List<ClientOperation> edits = alice.editAtRandom(3);
        append(log, document, edits.subList(0, 1));
        ClientOperation fromBob = bob.type("b");

        AppendResult result = log.append(document, List.of(
                new Submitted("thief", edits.get(1)), new Submitted("bob", fromBob)), ADMIT_ALL);
        assertEquals(Map.of(id(alice), "replica belongs to another user"), result.refused());
        assertEquals(List.of(new LoggedOperation(2, fromBob)), result.appended());
        assertEquals(range(3, 4), seqs(append(log, document, edits).appended()));
    }

    @Test
    void refusedOperationBlocksOnlyItsOwnReplica() {
        List<ClientOperation> edits = alice.editAtRandom(3);
        ClientOperation fromBob = bob.type("b");
        List<Long> lockedAt = new ArrayList<>();
        Admission refuseSecond = new Admission() {
            @Override
            public void lockedAt(long head) {
                lockedAt.add(head);
            }

            @Override
            public Optional<String> problemWith(ClientOperation operation) {
                return operation.equals(edits.get(1)) ? Optional.of("no") : Optional.empty();
            }
        };
        List<Submitted> batch = new ArrayList<>();
        edits.forEach(edit -> batch.add(new Submitted("alice", edit)));
        batch.add(new Submitted("bob", fromBob));

        AppendResult result = log.append(document, batch, refuseSecond);
        assertEquals(List.of(0L), lockedAt);
        assertEquals(Map.of(id(alice), "no"), result.refused());
        assertEquals(List.of(new LoggedOperation(1, edits.get(0)), new LoggedOperation(2, fromBob)),
                result.appended());
    }

    @Test
    void rejectsAnInsertSubmittedUnderAnotherReplica() {
        Insert insert = (Insert) alice.type("a").operation();
        assertThrows(IllegalArgumentException.class,
                () -> new ClientOperation(id(bob), 1, insert));
        assertThrows(IllegalArgumentException.class,
                () -> new ClientOperation(id(alice), 0, insert));
    }

    @Test
    void replayRebuildsTheDocumentAcrossPages() {
        List<ClientOperation> edits = alice.editAtRandom(2_000);
        append(log, document, edits);
        DocumentLoader.LoadedDocument loaded = new DocumentLoader(log).load(document, id(bob));
        assertEquals(alice.replica.elements(), loaded.replica().elements());
        assertEquals(2_000, loaded.seq());
    }

    @Test
    void missingOperationIsReportedInsteadOfSkipped() {
        append(log, document, alice.editAtRandom(5));
        execute("DELETE FROM operations WHERE doc_id = ? AND server_seq = 3");
        assertFailsWith("has no operation 3", () -> log.readAfter(document, 0, 100));
        assertFailsWith("has no operation 3", () -> log.readAfter(document, 2, 100));
        assertEquals(range(4, 5), seqs(log.readAfter(document, 3, 100)));
    }

    @Test
    void missingTailIsReportedOnLoad() {
        append(log, document, alice.editAtRandom(5));
        execute("DELETE FROM operations WHERE doc_id = ? AND server_seq = 5");
        assertFailsWith("ends at 4 but its head is 5",
                () -> new DocumentLoader(log).load(document, id(bob)));
    }

    @Test
    void unreadableOperationIsReported() {
        append(log, document, alice.editAtRandom(5));
        execute("UPDATE operations SET payload = '\\x09' WHERE doc_id = ? AND server_seq = 2");
        assertFailsWith("operation 2 is unreadable", () -> log.readAfter(document, 0, 100));
    }

    private void execute(String sql) {
        assertEquals(1, new JdbcTemplate(dataSource).update(sql, document));
    }

    private static void assertFailsWith(String message, Executable action) {
        String actual = assertThrows(CorruptLogException.class, action).getMessage();
        assertTrue(actual.contains(message), actual);
    }

    @Test
    void operationReferringToAnUnknownCharacterIsReportedOnLoad() {
        Delete dangling = new Delete(List.of(new IdRange(new ElementId(99, id(bob)), 1)));
        append(log, document, List.of(new ClientOperation(id(alice), 1, dangling)));
        DocumentLoader loader = new DocumentLoader(log);
        assertFailsWith("operation 1 refers to", () -> loader.load(document, id(bob)));
    }
}
