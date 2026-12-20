package collab.server.session;

import collab.server.log.ClientOperation;
import collab.server.log.DocumentLoader;
import collab.server.log.LogTruncatedException;
import collab.server.log.LoggedOperation;
import collab.server.log.OperationLog;
import collab.server.log.Snapshot;
import collab.server.protocol.MessageCodec;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;

/** The documents that clients have open on this instance. */
public final class DocumentSessions {

    private final OperationLog log;
    private final Fanout fanout;
    private final Executor pool;
    private final ConcurrentMap<UUID, DocumentSession> sessions = new ConcurrentHashMap<>();

    public DocumentSessions(OperationLog log, Fanout fanout, Executor pool) {
        this.log = log;
        this.fanout = fanout;
        this.pool = pool;
    }

    /**
     * Brings a client up to date and subscribes it. Blocks for as long as a long history takes to
     * send, which is why that part happens here and not in the session that everyone shares.
     */
    public void join(ClientConnection client, UUID documentId, long cursor, int epoch) {
        if (cursor > 0 && (epoch != log.epoch(documentId) || cursor > log.headSeq(documentId))) {
            client.close(CloseReason.RESET, "the cursor is not valid here");
            return;
        }
        long sent = cursor;
        while (client.isOpen()) {
            List<LoggedOperation> page;
            try {
                page = log.readAfter(documentId, sent, DocumentSession.PAGE_SIZE);
            } catch (LogTruncatedException e) {
                sent = sendSnapshot(client, documentId);
                continue;
            }
            if (page.size() < DocumentSession.PAGE_SIZE) {
                subscribe(client, documentId, sent);
                return;
            }
            client.sendAndWait(MessageCodec.operations(page));
            sent += page.size();
        }
    }

    /** Replaces the client's state with the newest snapshot, and returns its position. */
    private long sendSnapshot(ClientConnection client, UUID documentId) {
        Snapshot snapshot = new DocumentLoader(log).newestReadableSnapshot(documentId);
        client.sendAndWait(MessageCodec.snapshot(snapshot.upToSeq(), snapshot.state()));
        return snapshot.upToSeq();
    }

    private void subscribe(ClientConnection client, UUID documentId, long cursor) {
        sessions.computeIfAbsent(documentId, this::open)
                .join(client, cursor, () -> subscribe(client, documentId, cursor));
    }

    private DocumentSession open(UUID documentId) {
        return new DocumentSession(
                documentId, log, fanout, pool, () -> sessions.remove(documentId));
    }

    public void submit(ClientConnection client, UUID documentId, List<ClientOperation> operations) {
        DocumentSession session = sessions.get(documentId);
        if (session == null) {
            client.close(CloseReason.TRY_AGAIN, "the document is not open");
        } else {
            session.submit(client, operations);
        }
    }

    /** {@link ClientConnection#isOpen} must already be false, or a pending join could be missed. */
    public void leave(ClientConnection client, UUID documentId) {
        DocumentSession session = sessions.get(documentId);
        if (session != null) {
            session.leave(client);
        }
    }

    public void presence(ClientConnection client, UUID documentId, String message) {
        DocumentSession session = sessions.get(documentId);
        if (session != null) {
            session.presence(client, message);
        }
    }

    /** Passes on what {@link Fanout#publishPresence} sent, if the document is open here. */
    public void heardPresence(UUID documentId, String sessionId, String message) {
        DocumentSession session = sessions.get(documentId);
        if (session != null) {
            session.heardPresence(sessionId, message);
        }
    }

    /** Passes on what {@link Fanout#publish} sent, if the document is open here. */
    public void heard(UUID documentId, long to, String message) {
        DocumentSession session = sessions.get(documentId);
        if (session != null) {
            session.heard(to, message);
        }
    }

    /**
     * Compares every open document with the log. A lost fan-out message is otherwise noticed only
     * when the next one arrives, and nothing may follow the last.
     */
    public void pollHeads() {
        if (!sessions.isEmpty()) {
            log.heads(sessions.keySet()).forEach((documentId, head) -> heard(documentId, head, null));
        }
    }

    public int openCount() {
        return sessions.size();
    }
}
