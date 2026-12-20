package collab.server.web;

import collab.crdt.Element;
import collab.crdt.Insert;
import collab.crdt.Operation;
import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import collab.crdt.SnapshotCodec;
import collab.crdt.SnapshotFormatException;
import collab.server.log.ClientOperation;
import collab.server.protocol.MessageCodec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Follows the synchronisation rules in docs/PROTOCOL.md: edits apply at once and wait in an outbox
 * until they come back from the server; after a lost connection it resumes from its cursor. Any
 * broken promise by the server is recorded in {@link #violations}.
 */
final class ScriptedClient {

    private static final JsonMapper JSON = new JsonMapper();
    private static final List<String> TEXTS = List.of("ab", "\u00e9", "\u20ac", "\uD83D\uDC4B");
    private static final int OPERATIONS_PER_MESSAGE = 100;

    private final IntSupplier port;
    private final String token;
    private final Random random;
    private Replica replica = new Replica(ReplicaId.random());
    private final List<String> presences = new ArrayList<>();
    private final List<ClientOperation> outbox = new ArrayList<>();
    private final List<String> violations = new ArrayList<>();
    private final List<Integer> closeCodes = new ArrayList<>();
    private RawSocket socket;
    private boolean ready;
    private boolean stopped;
    private long cursor;
    private int epoch;
    private long clientSeq;

    ScriptedClient(IntSupplier port, String token, long seed) {
        this.port = port;
        this.token = token;
        this.random = new Random(seed);
    }

    /** Keeps trying until connected, and reconnects whenever the connection is lost. */
    ScriptedClient start() {
        RawSocket opened;
        try {
            opened = RawSocket.connect(port.getAsInt(), this::onMessage, this::onClose);
        } catch (RuntimeException serverDown) {
            retryLater();
            return this;
        }
        synchronized (this) {
            socket = opened;
            ObjectNode hello = JSON.createObjectNode().put("type", "hello").put("protocol", 1)
                    .put("token", token).put("cursor", cursor).put("epoch", epoch);
            socket.send(hello.toString());
        }
        return this;
    }

    private void retryLater() {
        CompletableFuture.delayedExecutor(20 + random.nextInt(80), TimeUnit.MILLISECONDS)
                .execute(() -> {
                    if (!isStopped()) {
                        start();
                    }
                });
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    private void onClose(int code) {
        synchronized (this) {
            ready = false;
            closeCodes.add(code);
            if (code >= 4400) {
                violations.add("server closed with " + code);
                return;
            }
        }
        retryLater();
    }

    private synchronized void onMessage(String text) {
        JsonNode message = JSON.readTree(text);
        switch (message.get("type").asString()) {
            case "ops" -> onOperations(message);
            case "ready" -> {
                if (message.get("seq").asLong() != cursor) {
                    violations.add("ready at " + message.get("seq") + " but cursor is " + cursor);
                }
                epoch = message.get("epoch").asInt();
                ready = true;
                send(outbox);
            }
            case "snapshot" -> onSnapshot(message);
            case "progress" -> confirm(
                    ReplicaId.parse(message.get("replica").asString()), message.get("clientSeq").asLong());
            case "presence" -> presences.add(text);
            default -> violations.add("unexpected " + text);
        }
    }

    /** Replaces the state, then applies again what the server has not confirmed. */
    private void onSnapshot(JsonNode message) {
        long seq = message.get("seq").asLong();
        if (seq <= cursor) {
            violations.add("snapshot at " + seq + " but cursor is " + cursor);
        }
        try {
            replica = SnapshotCodec.decode(
                    Base64.getDecoder().decode(message.get("data").asString()), replica.id());
        } catch (SnapshotFormatException e) {
            violations.add("unreadable snapshot: " + e.getMessage());
            return;
        }
        outbox.forEach(waiting -> replica.receive(waiting.operation()));
        cursor = seq;
    }

    private void onOperations(JsonNode message) {
        if (message.get("from").asLong() != cursor + 1) {
            violations.add("operations from " + message.get("from") + " but cursor is " + cursor);
        }
        for (ClientOperation operation : MessageCodec.readOperations(message)) {
            if (replica.receive(operation.operation()) == Replica.ReceiveResult.BUFFERED) {
                violations.add("operation arrived before its dependency: " + operation);
            }
            confirm(operation.replica(), operation.clientSeq());
            cursor++;
        }
    }

    private void confirm(ReplicaId author, long upTo) {
        outbox.removeIf(waiting ->
                waiting.replica().equals(author) && waiting.clientSeq() <= upTo);
    }

    private void send(List<ClientOperation> operations) {
        for (int i = 0; i < operations.size(); i += OPERATIONS_PER_MESSAGE) {
            ObjectNode message = JSON.createObjectNode().put("type", "ops");
            MessageCodec.writeOperations(message,
                    operations.subList(i, Math.min(i + OPERATIONS_PER_MESSAGE, operations.size())));
            socket.send(message.toString());
        }
    }

    synchronized Insert insert(int position, String text) {
        Insert insert = replica.insertLocal(position, text);
        submit(insert);
        return insert;
    }

    synchronized void editAtRandom() {
        boolean delete = replica.length() > 0 && random.nextInt(4) == 0;
        submit(delete
                ? replica.deleteLocal(random.nextInt(replica.length()), 1)
                : replica.insertLocal(
                        random.nextInt(replica.length() + 1), TEXTS.get(random.nextInt(TEXTS.size()))));
    }

    /** The operation must already be applied here. */
    synchronized void submit(Operation operation) {
        ClientOperation numbered = new ClientOperation(replica.id(), ++clientSeq, operation);
        outbox.add(numbered);
        if (ready) {
            send(List.of(numbered));
        }
    }

    /** Loses the network. The client notices and reconnects. */
    void dropConnection() {
        RawSocket current;
        synchronized (this) {
            current = socket;
        }
        if (current != null) {
            current.abort();
        }
    }

    void stop() {
        synchronized (this) {
            stopped = true;
        }
        dropConnection();
    }

    synchronized boolean isSyncedAt(long seq) {
        return ready && outbox.isEmpty() && cursor == seq;
    }

    synchronized boolean isReady() {
        return ready;
    }

    synchronized long editCount() {
        return clientSeq;
    }

    synchronized int waiting() {
        return outbox.size();
    }

    synchronized String text() {
        return replica.text();
    }

    synchronized List<Element> elements() {
        return replica.elements();
    }

    synchronized List<String> presences() {
        return List.copyOf(presences);
    }

    /** Sends where this client's cursor is, at the start of the document. */
    synchronized void sendPresence(String name) {
        socket.send("{\"type\":\"presence\",\"name\":\"" + name + "\",\"replica\":\""
                + replica.id() + "\",\"anchor\":null,\"head\":null}");
    }

    synchronized List<String> violations() {
        return List.copyOf(violations);
    }

    synchronized List<Integer> closeCodes() {
        return List.copyOf(closeCodes);
    }
}
