package collab.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import collab.server.log.ClientOperation;
import collab.server.log.Compactor;
import collab.server.log.OperationLog;
import collab.server.log.TestDatabase;
import collab.server.protocol.ClientMessage;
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
        final String id = UUID.randomUUID().toString();
        boolean open = true;

        @Override
        public String userId() {
            return "user";
        }

        @Override
        public String id() {
            return id;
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
                case "snapshot" -> "snapshot " + message.get("seq").asLong();
                case "presence" -> message.has("gone")
                        ? "gone " + message.get("session").asString()
                        : "presence " + message.get("session").asString() + " "
                                + message.get("name").asString();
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
        return new DocumentSessions(using, Fanout.NONE, Runnable::run);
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

    /** What one instance published, for the test to deliver to another, or not. */
    private record Published(long to, String message) {
    }

    private DocumentSessions publishingInstance(List<Published> published) {
        return new DocumentSessions(log, (documentId, to, message) -> {
            assertEquals(document, documentId);
            published.add(new Published(to, message));
        }, Runnable::run);
    }

    private static void deliver(DocumentSessions to, UUID documentId, Published published) {
        to.heard(documentId, published.to(), published.message());
    }

    @Test
    void publishedOperationsReachAnotherInstanceInOrderAndOnce() {
        List<Published> published = new ArrayList<>();
        DocumentSessions writing = publishingInstance(published);
        DocumentSessions reading = instance(log);
        FakeClient writer = join(writing, 0);
        FakeClient reader = join(reading, 0);
        writing.submit(writer, document, type("a"));
        writing.submit(writer, document, type("b"));
        assertEquals(List.of(new Published(1, published.get(0).message()),
                new Published(2, published.get(1).message())), published);

        published.forEach(message -> deliver(reading, document, message));
        published.forEach(message -> deliver(reading, document, message));
        assertEquals(List.of("ready 0", "ops 1-1", "ops 2-2"), reader.events);
    }

    @Test
    void gapsAndMessagesWithoutOperationsAreFilledFromTheLog() {
        List<Published> published = new ArrayList<>();
        DocumentSessions writing = publishingInstance(published);
        DocumentSessions reading = instance(log);
        FakeClient writer = join(writing, 0);
        FakeClient reader = join(reading, 0);
        for (String text : List.of("a", "b", "c")) {
            writing.submit(writer, document, type(text));
        }
        // A gap means the log is ahead, so everything up to its head is read at once.
        deliver(reading, document, published.get(1));
        assertEquals(List.of("ready 0", "ops 1-3"), reader.events);
        deliver(reading, document, published.get(0));
        reading.heard(document, 3, null);
        assertEquals(List.of("ready 0", "ops 1-3"), reader.events);

        writing.submit(writer, document, type("d"));
        reading.heard(document, 4, null);
        assertEquals(List.of("ready 0", "ops 1-3", "ops 4-4"), reader.events);
    }

    @Test
    void pollingFindsWhatTheLastLostMessageAnnounced() {
        DocumentSessions writing = instance(log);
        DocumentSessions reading = instance(log);
        FakeClient reader = join(reading, 0);
        writing.submit(join(writing, 0), document, type("a"));
        reading.pollHeads();
        reading.pollHeads();
        assertEquals(List.of("ready 0", "ops 1-1"), reader.events);
        instance(log).pollHeads();
        reading.heard(UUID.randomUUID(), 5, null);
    }

    @Test
    void largePagesAreAnnouncedWithoutTheirOperations() {
        List<Published> published = new ArrayList<>();
        DocumentSessions writing = publishingInstance(published);
        DocumentSessions reading = instance(log);
        FakeClient reader = join(reading, 0);
        writing.submit(join(writing, 0), document, type("x".repeat(DocumentSession.MAX_PUBLISHED_CHARS)));
        assertEquals(List.of(new Published(1, null)), published);
        deliver(reading, document, published.get(0));
        assertEquals(List.of("ready 0", "ops 1-1"), reader.events);
    }

    @Test
    void readFailureWhileCatchingUpDisconnectsEveryone() {
        AtomicBoolean failing = new AtomicBoolean();
        DocumentSessions reading = instance(new OperationLog(TestDatabase.failingReads(pool, failing::get)));
        FakeClient reader = join(reading, 0);
        instance(log).submit(join(instance(log), 0), document, type("a"));
        failing.set(true);
        reading.heard(document, 1, null);
        assertEquals(List.of("ready 0", "TRY_AGAIN"), reader.events);
        assertEquals(0, reading.openCount());
    }

    @Test
    void clientsBehindTheFloorStartFromTheNewestSnapshot() {
        DocumentSessions sessions = instance(log);
        FakeClient writer = join(sessions, 0);
        Compactor compactor = new Compactor(log, 3, 1);
        for (String text : List.of("a", "b", "c", "d", "e", "f", "g")) {
            sessions.submit(writer, document, type(text));
            compactor.compact(document);
        }
        // Snapshots at 3 and 6; only what the older one covers is deleted.
        assertEquals(3, log.floor(document));

        assertEquals(List.of("snapshot 6", "ops 7-7", "ready 7"), join(sessions, 0).events);
        assertEquals(List.of("snapshot 6", "ops 7-7", "ready 7"), join(sessions, 2).events);
        assertEquals(List.of("ops 4-7", "ready 7"), join(sessions, 3).events);
    }

    private static String presence(FakeClient from, String name) {
        return MessageCodec.presence(from.id, new ClientMessage.Presence(
                name, ReplicaId.random(), null, null));
    }

    @Test
    void presenceReachesOthersAndNewcomersButNotTheSender() {
        DocumentSessions sessions = instance(log);
        FakeClient asha = join(sessions, 0);
        FakeClient ben = join(sessions, 0);
        sessions.presence(asha, document, presence(asha, "Asha"));
        sessions.presence(asha, document, presence(asha, "Asha moved"));
        assertEquals(List.of("ready 0"), asha.events);
        assertEquals(List.of("ready 0", "presence " + asha.id + " Asha",
                "presence " + asha.id + " Asha moved"), ben.events);

        FakeClient late = join(sessions, 0);
        assertEquals(List.of("ready 0", "presence " + asha.id + " Asha moved"), late.events);

        asha.open = false;
        sessions.leave(asha, document);
        assertEquals("gone " + asha.id, ben.events.get(ben.events.size() - 1));
        assertEquals(List.of("ready 0"), join(sessions, 0).events);
    }

    @Test
    void presenceCrossesInstancesButNotBackToItsOwn() {
        List<String> published = new ArrayList<>();
        DocumentSessions here = new DocumentSessions(log, new Fanout() {
            @Override
            public void publish(UUID documentId, long to, String message) {
            }

            @Override
            public void publishPresence(UUID documentId, String session, String message) {
                published.add(session + " " + message);
            }
        }, Runnable::run);
        DocumentSessions elsewhere = instance(log);
        FakeClient asha = join(here, 0);
        FakeClient ben = join(elsewhere, 0);
        String message = presence(asha, "Asha");
        here.presence(asha, document, message);
        assertEquals(List.of(asha.id + " " + message), published);

        elsewhere.heardPresence(document, asha.id, message);
        here.heardPresence(document, asha.id, message);
        assertEquals(List.of("ready 0", "presence " + asha.id + " Asha"), ben.events);
        assertEquals(List.of("ready 0"), asha.events);

        elsewhere.heardPresence(document, asha.id, MessageCodec.presenceGone(asha.id));
        assertEquals(List.of("ready 0"), join(elsewhere, 0).events);
        assertEquals("gone " + asha.id, ben.events.get(ben.events.size() - 1));
    }

    @Test
    void presenceOfSomeoneWhoHasNotJoinedIsIgnored() {
        DocumentSessions sessions = instance(log);
        FakeClient member = join(sessions, 0);
        FakeClient stranger = new FakeClient();
        sessions.presence(stranger, document, presence(stranger, "Nobody"));
        sessions.presence(member, UUID.randomUUID(), presence(member, "Elsewhere"));
        assertEquals(List.of("ready 0"), member.events);
    }

    @Test
    void closedSessionSendsNewcomersElsewhere() {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicBoolean redirected = new AtomicBoolean();
        DocumentSession session =
                new DocumentSession(document, log, Fanout.NONE, Runnable::run, () -> closed.set(true));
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
