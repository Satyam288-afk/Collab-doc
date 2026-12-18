package collab.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import collab.server.log.ClientOperation;
import collab.server.log.OperationLog;
import collab.server.log.TestDatabase;
import collab.server.protocol.MessageCodec;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs sessions on the calling thread, so that failures and races happen at an exact moment. The
 * database is real.
 */
class DocumentSessionTest {

    private final HikariDataSource pool = TestDatabase.connect();
    private final OperationLog log = new OperationLog(pool);
    private final UUID document = UUID.randomUUID();
    private final Replica author = new Replica(ReplicaId.random());
    private long clientSeq;

    /** Records what it is sent, in a short form such as "ops 1-2", "ready 2" or "TRY_AGAIN". */
    private static final class FakeClient implements ClientConnection {
        final List<String> events = new ArrayList<>();
        private boolean open = true;

        @Override
        public String userId() {
            return "user";
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void send(String text) {
            if (!open) {
                return;
            }
            JsonNode message = new JsonMapper().readTree(text);
            events.add(switch (message.get("type").asString()) {
                case "ops" -> {
                    long from = message.get("from").asLong();
                    int count = MessageCodec.readOperations(message).size();
                    yield "ops " + from + "-" + (from + count - 1);
                }
                case "ready" -> "ready " + message.get("seq").asLong();
                case "progress" -> "progress " + message.get("clientSeq").asLong();
                default -> text;
            });
        }

        @Override
        public void sendAndWait(String message) {
            send(message);
        }

        @Override
        public void close(CloseReason reason, String detail) {
            if (open) {
                open = false;
                events.add(reason.name());
            }
        }
    }

    @BeforeEach
    void createDocument() {
        log.createDocument(document, "Test");
    }

    @AfterEach
    void close() {
        pool.close();
    }

    private DocumentSessions instance(OperationLog using) {
        return new DocumentSessions(using, Runnable::run);
    }

    private FakeClient join(DocumentSessions sessions, long cursor) {
        FakeClient client = new FakeClient();
        sessions.join(client, document, cursor, 1);
        return client;
    }

    private List<ClientOperation> type(String text) {
        return List.of(new ClientOperation(
                author.id(), ++clientSeq, author.insertLocal(author.length(), text)));
    }

    /**
     * The edit is already in the session's memory when the commit fails. Nobody knows whether it was
     * stored, so that memory must not be used again.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedCommitDisconnectsEveryoneAndForgetsTheState(boolean committed) {
        AtomicBoolean failing = new AtomicBoolean();
        DocumentSessions sessions = instance(
                new OperationLog(TestDatabase.failingCommits(pool, failing::get, committed)));
        FakeClient writer = join(sessions, 0);
        FakeClient reader = join(sessions, 0);
        sessions.submit(writer, document, type("a"));

        failing.set(true);
        List<ClientOperation> uncertain = type("b");
        sessions.submit(writer, document, uncertain);
        assertEquals(List.of("ready 0", "ops 1-1", "TRY_AGAIN"), writer.events);
        assertEquals(List.of("ready 0", "ops 1-1", "TRY_AGAIN"), reader.events);
        assertEquals(0, sessions.openCount());

        failing.set(false);
        FakeClient again = join(sessions, 1);
        sessions.submit(again, document, uncertain);
        assertEquals(committed
                ? List.of("ops 2-2", "ready 2", "progress 2")
                : List.of("ready 1", "ops 2-2"), again.events);
        assertEquals(2, log.headSeq(document));
    }

    @Test
    void joiningShowsEveryoneWhatAnotherInstanceWrote() {
        DocumentSessions first = instance(log);
        DocumentSessions second = instance(log);
        FakeClient early = join(first, 0);
        FakeClient elsewhere = join(second, 0);
        second.submit(elsewhere, document, type("a"));
        assertEquals(List.of("ready 0"), early.events);

        FakeClient late = join(first, 0);
        assertEquals(List.of("ops 1-1", "ready 1"), late.events);
        assertEquals(List.of("ready 0", "ops 1-1"), early.events);
    }

    @Test
    void writingDeliversWhatAnotherInstanceWroteFirst() {
        DocumentSessions first = instance(log);
        DocumentSessions second = instance(log);
        FakeClient here = join(first, 0);
        second.submit(join(second, 0), document, type("a"));
        first.submit(here, document, type("b"));
        assertEquals(List.of("ready 0", "ops 1-1", "ops 2-2"), here.events);
    }

    @Test
    void closedSessionSendsNewcomersElsewhere() {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean redirected = new AtomicBoolean();
        DocumentSession session =
                new DocumentSession(document, log, Runnable::run, () -> closed.set(true));
        FakeClient first = new FakeClient();
        session.join(first, 0, () -> { });
        session.leave(first);
        assertTrue(closed.get());

        FakeClient late = new FakeClient();
        session.join(late, 0, () -> redirected.set(true));
        assertTrue(redirected.get());
        assertEquals(List.of(), late.events);
    }
}
