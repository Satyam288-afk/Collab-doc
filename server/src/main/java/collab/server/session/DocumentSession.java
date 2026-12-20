package collab.server.session;

import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import collab.server.log.AppendResult;
import collab.server.log.ClientOperation;
import collab.server.log.DocumentLoader;
import collab.server.log.LogTruncatedException;
import collab.server.log.LoggedOperation;
import collab.server.log.OperationLog;
import collab.server.log.OperationLog.Submitted;
import collab.server.protocol.MessageCodec;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One document while clients have it open here. Everything below runs in {@link #mailbox}, one task
 * at a time, so the fields need no locks.
 *
 * <p>While a transaction runs, new submissions queue up and then share the next one. Batches
 * therefore grow exactly when the database is the bottleneck.
 *
 * <p>Other instances write to the same log. What they stored is learnt from {@link #heard}, and in
 * any case before this session writes, since its replica must judge new operations against it.
 *
 * <p>After any unexpected error the session does not try to repair itself. It disconnects everyone
 * and is thrown away. Clients reconnect, the state is rebuilt from the log, and resending is safe.
 */
final class DocumentSession {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentSession.class);
    private static final int MAX_BATCH = 1_000;
    private static final int MAX_QUEUED = 20_000;
    static final int PAGE_SIZE = 500;
    /** Larger pages are announced without their operations, which receivers then read. */
    static final int MAX_PUBLISHED_CHARS = 128 * 1024;

    private record Submission(ClientConnection client, List<ClientOperation> operations) {
    }

    private record Seen(String message, long atNanos) {
    }

    /** Clients send presence at least every 10 seconds, so anything older is someone gone. */
    private static final long PRESENCE_LIFETIME_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final UUID documentId;
    private final OperationLog log;
    private final Fanout fanout;
    private final Runnable onClosed;
    private final SerialExecutor mailbox;
    private final Queue<Submission> submissions = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();

    private final Set<ClientConnection> clients = new LinkedHashSet<>();
    /** The latest presence of everyone here or elsewhere, for newcomers. Never stored. */
    private final Map<String, Seen> presences = new LinkedHashMap<>();
    /** Every operation up to {@link #seq}, and nothing else. Null until the first client joins. */
    private Replica replica;
    private long seq;
    private int epoch;
    private boolean closed;

    DocumentSession(
            UUID documentId, OperationLog log, Fanout fanout, Executor pool, Runnable onClosed) {
        this.documentId = documentId;
        this.log = log;
        this.fanout = fanout;
        this.onClosed = onClosed;
        this.mailbox = new SerialExecutor(pool);
    }

    /**
     * Sends the client what it still lacks after {@code cursor} and subscribes it. Both happen in
     * one mailbox task, so no operation can slip between them.
     *
     * @param ifClosed runs instead if this session has already ended; the caller needs a new one
     */
    void join(ClientConnection client, long cursor, Runnable ifClosed) {
        mailbox.execute(() -> {
            if (closed) {
                ifClosed.run();
                return;
            }
            guarded(client, () -> {
                load();
                deliver(catchUp());
                // A client that left while joining has already been through leave().
                if (client.isOpen()) {
                    try {
                        sendSince(cursor, client);
                        client.send(MessageCodec.ready(seq, epoch));
                        clients.add(client);
                        sendPresences(client);
                    } catch (LogTruncatedException e) {
                        // Compacted while it joined. Its next attempt starts from the snapshot.
                        client.close(CloseReason.TRY_AGAIN, "the document was compacted");
                    }
                }
                closeIfEmpty();
            });
        });
    }

    void leave(ClientConnection client) {
        mailbox.execute(() -> {
            if (clients.remove(client)) {
                if (presences.remove(client.id()) != null) {
                    String gone = MessageCodec.presenceGone(client.id());
                    clients.forEach(each -> each.send(gone));
                    fanout.publishPresence(documentId, client.id(), gone);
                }
                closeIfEmpty();
            }
        });
    }

    /** @param message as made by {@link MessageCodec#presence}, with the client's ID */
    void presence(ClientConnection from, String message) {
        mailbox.execute(() -> {
            if (closed || !clients.contains(from)) {
                return;
            }
            presences.put(from.id(), new Seen(message, System.nanoTime()));
            clients.stream().filter(client -> client != from).forEach(client -> client.send(message));
            fanout.publishPresence(documentId, from.id(), message);
        });
    }

    /** Presence that any instance published, this one included. */
    void heardPresence(String session, String message) {
        mailbox.execute(() -> {
            if (closed || clients.stream().anyMatch(client -> client.id().equals(session))) {
                return;
            }
            if (MessageCodec.isPresenceGone(message)) {
                presences.remove(session);
            } else {
                presences.put(session, new Seen(message, System.nanoTime()));
            }
            clients.forEach(client -> client.send(message));
        });
    }

    private void sendPresences(ClientConnection client) {
        long now = System.nanoTime();
        presences.values().removeIf(seen -> now - seen.atNanos() > PRESENCE_LIFETIME_NANOS);
        presences.values().forEach(seen -> client.send(seen.message()));
    }

    void submit(ClientConnection client, List<ClientOperation> operations) {
        if (queued.addAndGet(operations.size()) > MAX_QUEUED) {
            queued.addAndGet(-operations.size());
            client.close(CloseReason.TRY_AGAIN, "too many operations are waiting");
            return;
        }
        submissions.add(new Submission(client, operations));
        mailbox.execute(this::storeWaiting);
    }

    /**
     * Some instance, possibly this one, stored operations up to {@code to}. Repeats, old news and
     * messages in the wrong order are all harmless: anything not next in line is read from the log,
     * which already holds it, because it is published only after the commit.
     *
     * @param message as given to {@link Fanout#publish}
     */
    void heard(long to, String message) {
        mailbox.execute(() -> {
            if (closed || replica == null || to <= seq) {
                return;
            }
            guarded(null, () -> {
                List<LoggedOperation> page = message == null ? List.of() : MessageCodec.readLogged(message);
                if (!page.isEmpty() && page.get(0).serverSeq() == seq + 1) {
                    page.forEach(logged -> replica.receive(logged.operation().operation()));
                    seq = page.get(page.size() - 1).serverSeq();
                    clients.forEach(client -> client.send(message));
                } else {
                    deliver(catchUp());
                }
            });
        });
    }

    private void load() {
        if (replica == null) {
            epoch = log.epoch(documentId);
            DocumentLoader.LoadedDocument loaded =
                    new DocumentLoader(log).load(documentId, ReplicaId.random());
            replica = loaded.replica();
            seq = loaded.seq();
        }
    }

    private void storeWaiting() {
        List<Submission> batch = new ArrayList<>();
        List<Submitted> operations = new ArrayList<>();
        while (operations.size() < MAX_BATCH) {
            Submission next = submissions.poll();
            if (next == null) {
                break;
            }
            queued.addAndGet(-next.operations().size());
            batch.add(next);
            next.operations().forEach(
                    operation -> operations.add(new Submitted(next.client().userId(), operation)));
        }
        if (closed || operations.isEmpty()) {
            return;
        }
        guarded(batch.get(0).client(), () -> {
            List<LoggedOperation> missed = new ArrayList<>();
            AppendResult result = log.append(documentId, operations, admission(missed));
            if (!result.appended().isEmpty()) {
                seq = result.appended().get(result.appended().size() - 1).serverSeq();
            }
            deliver(missed);
            publish(deliver(result.appended()));
            // Built once: per submission, it made each batch cost the square of its size.
            Set<ClientOperation> appended = new HashSet<>();
            result.appended().forEach(logged -> appended.add(logged.operation()));
            batch.forEach(submission -> answer(submission, result, appended));
        });
    }

    /**
     * Applies each admitted operation at once, so that the next is judged with it in place. If the
     * transaction then fails, the replica is wrong, but {@link #guarded} discards it.
     */
    private OperationLog.Admission admission(List<LoggedOperation> missed) {
        return new OperationLog.Admission() {
            @Override
            public void lockedAt(long head) {
                if (head > seq) {
                    missed.addAll(catchUp());
                }
            }

            @Override
            public Optional<String> problemWith(ClientOperation operation) {
                Optional<String> problem = replica.problemWith(operation.operation());
                if (problem.isEmpty()) {
                    replica.receive(operation.operation());
                }
                return problem;
            }
        };
    }

    /** Applies committed operations that another instance wrote, and returns them. */
    private List<LoggedOperation> catchUp() {
        List<LoggedOperation> missed = new ArrayList<>();
        List<LoggedOperation> page;
        do {
            page = log.readAfter(documentId, seq, PAGE_SIZE);
            for (LoggedOperation logged : page) {
                replica.receive(logged.operation().operation());
                seq = logged.serverSeq();
            }
            missed.addAll(page);
        } while (page.size() == PAGE_SIZE);
        return missed;
    }

    /**
     * The author receives its own operations too: that is how it learns that they are stored.
     *
     * @return the messages sent, with the last sequence number in each
     */
    private Map<Long, String> deliver(List<LoggedOperation> operations) {
        Map<Long, String> messages = new LinkedHashMap<>();
        for (int from = 0; from < operations.size(); from += PAGE_SIZE) {
            List<LoggedOperation> page =
                    operations.subList(from, Math.min(from + PAGE_SIZE, operations.size()));
            String message = MessageCodec.operations(page);
            clients.forEach(client -> client.send(message));
            messages.put(page.get(page.size() - 1).serverSeq(), message);
        }
        return messages;
    }

    private void publish(Map<Long, String> messages) {
        messages.forEach((to, message) -> fanout.publish(
                documentId, to, message.length() > MAX_PUBLISHED_CHARS ? null : message));
    }

    private void sendSince(long cursor, ClientConnection client) {
        long sent = cursor;
        while (sent < seq) {
            List<LoggedOperation> page = log.readAfter(documentId, sent, PAGE_SIZE);
            // The log can be ahead of this session. Those operations will be delivered to everyone.
            List<LoggedOperation> known =
                    page.subList(0, (int) Math.min(page.size(), seq - sent));
            client.send(MessageCodec.operations(known));
            sent += known.size();
        }
    }

    /** Tells the client about anything it sent that was not new, next in line and acceptable. */
    private static void answer(
            Submission submission, AppendResult result, Set<ClientOperation> appended) {
        Set<ReplicaId> unanswered = new LinkedHashSet<>();
        for (ClientOperation operation : submission.operations()) {
            String refusal = result.refused().get(operation.replica());
            if (refusal != null) {
                submission.client().close(CloseReason.REFUSED, refusal);
                return;
            }
            if (!appended.contains(operation)) {
                unanswered.add(operation.replica());
            }
        }
        for (ReplicaId replica : unanswered) {
            submission.client().send(
                    MessageCodec.progress(replica, result.progress().get(replica)));
        }
    }

    /**
     * @param client to be disconnected on failure as well, since it may not have joined yet; null
     *     if there is no such client
     */
    private void guarded(ClientConnection client, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException | Error e) {
            LOG.warn("Closing the session of document {}; clients will reconnect", documentId, e);
            if (client != null) {
                clients.add(client);
            }
            clients.forEach(each -> each.close(CloseReason.TRY_AGAIN, "storage problem"));
            clients.clear();
            close();
        }
    }

    private void closeIfEmpty() {
        if (clients.isEmpty()) {
            close();
        }
    }

    private void close() {
        if (!closed) {
            closed = true;
            onClosed.run();
        }
    }
}
