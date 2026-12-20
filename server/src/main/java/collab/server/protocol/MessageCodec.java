package collab.server.protocol;

import collab.crdt.Delete;
import collab.crdt.ElementId;
import collab.crdt.IdRange;
import collab.crdt.Insert;
import collab.crdt.Operation;
import collab.crdt.ReplicaId;
import collab.server.log.ClientOperation;
import collab.server.log.LoggedOperation;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts protocol messages to and from JSON. Operations have the same shape as in the conformance
 * vectors: replicas are listed once per message, and everything else refers to them by index.
 */
public final class MessageCodec {

    public static final int PROTOCOL_VERSION = 1;

    private static final int MAX_OPERATIONS = 1_000;
    private static final int MAX_NAME = 40;
    private static final JsonMapper JSON = new JsonMapper();

    private MessageCodec() {
    }

    public static ClientMessage read(String text) throws ProtocolException {
        try {
            JsonNode message = JSON.readTree(text);
            return switch (string(message, "type")) {
                case "hello" -> {
                    long version = number(message.get("protocol"));
                    require(version == PROTOCOL_VERSION, "unsupported protocol " + version);
                    long cursor = number(message.get("cursor"));
                    yield new ClientMessage.Hello(string(message, "token"), cursor,
                            cursor == 0 ? 0 : Math.toIntExact(number(message.get("epoch"))));
                }
                case "ops" -> new ClientMessage.Submit(readOperations(message));
                case "ping" -> new ClientMessage.Ping();
                case "presence" -> readPresence(message);
                default -> throw new IllegalArgumentException("unknown message type");
            };
        } catch (JacksonException e) {
            throw new ProtocolException("invalid JSON", e);
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new ProtocolException(e.getMessage(), e);
        }
    }

    /** @throws IllegalArgumentException if any part is missing, has the wrong type or is invalid */
    public static List<ClientOperation> readOperations(JsonNode message) {
        List<ReplicaId> replicas = new ArrayList<>();
        for (JsonNode id : array(message, "replicas")) {
            require(id.isString(), "replica must be a string");
            replicas.add(ReplicaId.parse(id.asString()));
        }
        JsonNode nodes = array(message, "ops");
        require(nodes.size() <= MAX_OPERATIONS, "too many operations in one message");
        List<ClientOperation> operations = new ArrayList<>();
        for (JsonNode node : nodes) {
            operations.add(new ClientOperation(
                    replica(node.get("by"), replicas),
                    number(node.get("seq")),
                    readOperation(node, replicas)));
        }
        return operations;
    }

    private static Operation readOperation(JsonNode node, List<ReplicaId> replicas) {
        switch (string(node, "type")) {
            case "insert" -> {
                JsonNode origin = node.get("origin");
                require(origin != null, "origin is missing");
                return new Insert(
                        elementId(node.get("id"), replicas),
                        origin.isNull() ? ElementId.ROOT : elementId(origin, replicas),
                        string(node, "text"));
            }
            case "delete" -> {
                List<IdRange> ranges = new ArrayList<>();
                for (JsonNode range : array(node, "ranges")) {
                    ranges.add(new IdRange(
                            elementId(range, replicas), Math.toIntExact(number(range.get(2)))));
                }
                return new Delete(ranges);
            }
            default -> throw new IllegalArgumentException("unknown operation type");
        }
    }

    private static ClientMessage.Presence readPresence(JsonNode message) {
        String name = string(message, "name").strip();
        require(name.length() <= MAX_NAME, "name is too long");
        return new ClientMessage.Presence(name, ReplicaId.parse(string(message, "replica")),
                position(message.get("anchor")), position(message.get("head")));
    }

    /** {@code [counter, "replica"]}, or null for the start of the document. */
    private static ElementId position(JsonNode node) {
        require(node != null, "selection end is missing");
        if (node.isNull()) {
            return null;
        }
        require(node.isArray() && node.size() == 2 && node.get(1).isString(),
                "selection end must be [counter, replica]");
        return new ElementId(number(node.get(0)), ReplicaId.parse(node.get(1).asString()));
    }

    private static ElementId elementId(JsonNode node, List<ReplicaId> replicas) {
        require(node != null && node.isArray(), "character ID must be an array");
        return new ElementId(number(node.get(0)), replica(node.get(1), replicas));
    }

    private static ReplicaId replica(JsonNode node, List<ReplicaId> replicas) {
        long index = number(node);
        require(index < replicas.size(), "unknown replica index " + index);
        return replicas.get((int) index);
    }

    private static String string(JsonNode node, String field) {
        JsonNode value = node.get(field);
        require(value != null && value.isString(), field + " must be a string");
        return value.asString();
    }

    private static JsonNode array(JsonNode node, String field) {
        JsonNode value = node.get(field);
        require(value != null && value.isArray(), field + " must be an array");
        return value;
    }

    private static long number(JsonNode node) {
        require(node != null && node.isIntegralNumber() && node.canConvertToLong()
                && node.asLong() >= 0, "expected a non-negative whole number");
        return node.asLong();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    /** Reads a message written by {@link #operations}. */
    public static List<LoggedOperation> readLogged(String text) {
        JsonNode message = JSON.readTree(text);
        long from = number(message.get("from"));
        List<ClientOperation> operations = readOperations(message);
        List<LoggedOperation> logged = new ArrayList<>(operations.size());
        for (int i = 0; i < operations.size(); i++) {
            logged.add(new LoggedOperation(from + i, operations.get(i)));
        }
        return logged;
    }

    /** {@code operations} must be consecutive and not empty. */
    public static String operations(List<LoggedOperation> operations) {
        ObjectNode message = JSON.createObjectNode()
                .put("type", "ops")
                .put("from", operations.get(0).serverSeq());
        writeOperations(message, operations.stream().map(LoggedOperation::operation).toList());
        return message.toString();
    }

    public static void writeOperations(ObjectNode message, List<ClientOperation> operations) {
        List<ReplicaId> replicas = new ArrayList<>();
        ArrayNode nodes = JSON.createArrayNode();
        for (ClientOperation operation : operations) {
            ObjectNode node = nodes.addObject()
                    .put("by", indexOf(operation.replica(), replicas))
                    .put("seq", operation.clientSeq());
            if (operation.operation() instanceof Insert insert) {
                node.put("type", "insert");
                write(node.putArray("id"), insert.start(), replicas);
                if (insert.origin().equals(ElementId.ROOT)) {
                    node.putNull("origin");
                } else {
                    write(node.putArray("origin"), insert.origin(), replicas);
                }
                node.put("text", insert.text());
            } else {
                node.put("type", "delete");
                ArrayNode ranges = node.putArray("ranges");
                for (IdRange range : ((Delete) operation.operation()).targets()) {
                    write(ranges.addArray(), range.start(), replicas).add(range.length());
                }
            }
        }
        ArrayNode ids = message.putArray("replicas");
        replicas.forEach(id -> ids.add(id.toString()));
        message.set("ops", nodes);
    }

    private static ArrayNode write(ArrayNode node, ElementId id, List<ReplicaId> replicas) {
        return node.add(id.counter()).add(indexOf(id.replica(), replicas));
    }

    private static int indexOf(ReplicaId id, List<ReplicaId> replicas) {
        int index = replicas.indexOf(id);
        if (index < 0) {
            replicas.add(id);
            return replicas.size() - 1;
        }
        return index;
    }

    /** Replaces the client's state with the first {@code seq} operations of the log. */
    public static String snapshot(long seq, byte[] state) {
        return JSON.createObjectNode()
                .put("type", "snapshot")
                .put("seq", seq)
                .put("data", Base64.getEncoder().encodeToString(state))
                .toString();
    }

    public static String ready(long seq, int epoch) {
        return JSON.createObjectNode()
                .put("type", "ready").put("seq", seq).put("epoch", epoch).toString();
    }

    public static String progress(ReplicaId replica, long clientSeq) {
        return JSON.createObjectNode()
                .put("type", "progress")
                .put("replica", replica.toString())
                .put("clientSeq", clientSeq)
                .toString();
    }

    /** @param session identifies the connection, so that one person in two tabs shows twice */
    public static String presence(String session, ClientMessage.Presence presence) {
        ObjectNode message = JSON.createObjectNode()
                .put("type", "presence")
                .put("session", session)
                .put("name", presence.name())
                .put("replica", presence.replica().toString());
        writePosition(message, "anchor", presence.anchor());
        writePosition(message, "head", presence.head());
        return message.toString();
    }

    private static void writePosition(ObjectNode message, String field, ElementId position) {
        if (position == null) {
            message.putNull(field);
        } else {
            message.putArray(field).add(position.counter()).add(position.replica().toString());
        }
    }

    public static String presenceGone(String session) {
        return JSON.createObjectNode()
                .put("type", "presence").put("session", session).put("gone", true).toString();
    }

    public static boolean isPresenceGone(String message) {
        return JSON.readTree(message).path("gone").asBoolean(false);
    }

    public static String pong() {
        return "{\"type\":\"pong\"}";
    }
}
