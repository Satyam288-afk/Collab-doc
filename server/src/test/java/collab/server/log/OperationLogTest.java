package collab.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Delete;
import collab.crdt.ElementId;
import collab.crdt.IdRange;
import collab.crdt.Insert;
import collab.crdt.ReplicaId;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.Map;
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
        assertEquals(range(1, 4), seqs(log.append(document, edits.subList(0, 4)).appended()));
        assertEquals(range(5, 10), seqs(log.append(document, edits.subList(4, 10)).appended()));

        assertEquals(10, log.headSeq(document));
        assertEquals(edits, log.readAfter(document, 0, 100).stream()
                .map(LoggedOperation::operation).toList());
        assertEquals(range(4, 6), seqs(log.readAfter(document, 3, 3)));
        assertEquals(List.of(), log.readAfter(document, 10, 100));
    }

    @Test
    void resentOperationsAreConfirmedButNotStoredAgain() {
        List<ClientOperation> edits = alice.editAtRandom(5);
        log.append(document, edits.subList(0, 3));

        AppendResult overlap = log.append(document, edits);
        assertEquals(edits.subList(3, 5), overlap.appended().stream()
                .map(LoggedOperation::operation).toList());
        assertEquals(Map.of(id(alice), 5L), overlap.progress());

        AppendResult repeat = log.append(document, edits);
        assertEquals(List.of(), repeat.appended());
        assertEquals(Map.of(id(alice), 5L), repeat.progress());
        assertEquals(5, log.headSeq(document));
    }

    @Test
    void operationsAfterAGapAreRefusedWithoutAffectingOthers() {
        List<ClientOperation> edits = alice.editAtRandom(3);
        ClientOperation fromBob = bob.type("b");

        AppendResult result =
                log.append(document, List.of(edits.get(0), edits.get(2), fromBob));
        assertEquals(List.of(new LoggedOperation(1, edits.get(0)), new LoggedOperation(2, fromBob)),
                result.appended());
        assertEquals(Map.of(id(alice), 1L, id(bob), 1L), result.progress());

        assertEquals(range(3, 4), seqs(log.append(document, edits).appended()));
    }

    @Test
    void sameOperationTwiceInOneBatchIsStoredOnce() {
        ClientOperation edit = alice.type("a");
        assertEquals(range(1, 1), seqs(log.append(document, List.of(edit, edit)).appended()));
    }

    @Test
    void documentsAreIndependent() {
        UUID other = UUID.randomUUID();
        log.createDocument(other, "Other");
        ClientOperation edit = alice.type("a");
        log.append(document, List.of(edit));
        assertEquals(range(1, 1), seqs(log.append(other, List.of(edit)).appended()));
    }

    @Test
    void emptyBatchAndUnknownDocument() {
        assertEquals(List.of(), log.append(document, List.of()).appended());
        UUID unknown = UUID.randomUUID();
        List<ClientOperation> edit = List.of(alice.type("a"));
        assertThrows(DocumentNotFoundException.class, () -> log.append(unknown, edit));
        assertThrows(DocumentNotFoundException.class, () -> log.headSeq(unknown));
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
        log.append(document, edits);
        DocumentLoader.LoadedDocument loaded = new DocumentLoader(log).load(document, id(bob));
        assertEquals(alice.replica.elements(), loaded.replica().elements());
        assertEquals(2_000, loaded.seq());
    }

    @Test
    void missingOperationIsReportedInsteadOfSkipped() {
        log.append(document, alice.editAtRandom(5));
        execute("DELETE FROM operations WHERE doc_id = ? AND server_seq = 3");
        assertFailsWith("has no operation 3", () -> log.readAfter(document, 0, 100));
        assertFailsWith("has no operation 3", () -> log.readAfter(document, 2, 100));
        assertEquals(range(4, 5), seqs(log.readAfter(document, 3, 100)));
    }

    @Test
    void missingTailIsReportedOnLoad() {
        log.append(document, alice.editAtRandom(5));
        execute("DELETE FROM operations WHERE doc_id = ? AND server_seq = 5");
        assertFailsWith("ends at 4 but its head is 5",
                () -> new DocumentLoader(log).load(document, id(bob)));
    }

    @Test
    void unreadableOperationIsReported() {
        log.append(document, alice.editAtRandom(5));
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
        log.append(document, List.of(new ClientOperation(id(alice), 1, dangling)));
        DocumentLoader loader = new DocumentLoader(log);
        assertFailsWith("operation 1 refers to", () -> loader.load(document, id(bob)));
    }
}
