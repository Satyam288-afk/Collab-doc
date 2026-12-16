package collab.crdt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.History.Action;
import collab.crdt.History.Kind;
import collab.crdt.History.Step;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Keeps conformance/rga-v1.json, which every implementation must pass, in step with this one. The
 * format is described in conformance/README.md. Regenerate with {@code -Dvectors.write=true}.
 */
class ConformanceVectorsTest {

    private static final Path FILE = Path.of("..", "conformance", "rga-v1.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ReplicaId OBSERVER =
            ReplicaId.parse("12345678-0000-4000-8000-000000000000");
    private static final int RANDOM_CASES = 200;
    private static final List<String> TEXTS =
            List.of("a", "b", "c", "de", "fgh", "é", "😀", "x😀y");

    @BeforeAll
    static void regenerateIfAsked() throws IOException {
        if (Boolean.getBoolean("vectors.write")) {
            Files.writeString(FILE, generate());
        }
    }

    @Test
    void committedFileIsUpToDate() throws IOException {
        assertTrue(generate().equals(Files.readString(FILE)),
                "vectors changed; if that is intended, rerun with -Dvectors.write=true");
    }

    @Test
    void thisImplementationPassesTheCommittedFile() throws Exception {
        for (JsonNode vector : JSON.readTree(Files.readString(FILE))) {
            replay(vector);
        }
    }

    private static void replay(JsonNode vector) throws SnapshotFormatException {
        String name = vector.get("name").asString();
        List<ReplicaId> ids = new ArrayList<>();
        vector.get("replicas").forEach(id -> ids.add(ReplicaId.parse(id.asString())));
        List<Operation> operations = new ArrayList<>();
        vector.get("operations").forEach(node -> operations.add(readOperation(node, ids)));
        List<Element> expected = new ArrayList<>();
        vector.get("elements").forEach(node -> expected.add(readElement(node, ids)));

        List<Replica> authors = ids.stream().map(Replica::new).toList();
        for (JsonNode action : vector.get("session")) {
            Replica replica = authors.get(action.get("replica").asInt());
            Operation operation = operations.get(action.get("op").asInt());
            switch (action.get("do").asString()) {
                case "insert" -> assertEquals(operation, replica.insertLocal(
                        action.get("at").asInt(), action.get("text").asString()), name);
                case "delete" -> assertEquals(operation, replica.deleteLocal(
                        action.get("at").asInt(), action.get("count").asInt()), name);
                case "receive" -> replica.receive(operation);
                default -> throw new IllegalArgumentException(action.toString());
            }
        }
        byte[] snapshot = Base64.getDecoder().decode(vector.get("snapshot").asString());
        for (JsonNode schedule : vector.get("schedules")) {
            Replica replica = new Replica(OBSERVER);
            schedule.forEach(index -> replica.receive(operations.get(index.asInt())));
            assertEquals(expected, replica.elements(), name);
            assertEquals(vector.get("text").asString(), replica.text(), name);
            assertEquals(Base64.getEncoder().encodeToString(snapshot),
                    Base64.getEncoder().encodeToString(SnapshotCodec.encode(replica)), name);
        }
        assertEquals(expected, SnapshotCodec.decode(snapshot, OBSERVER).elements(), name);
    }

    private static String generate() {
        List<ObjectNode> vectors = new ArrayList<>();
        vectors.add(session("concurrent inserts at the same position", 2,
                insert(0, 0, "Hi"), receiveAll(1), insert(0, 2, "!"), insert(1, 2, "?")));
        vectors.add(session("clock must advance on receive", 2,
                insert(1, 0, "b"), receiveAll(0), insert(0, 0, "a")));
        vectors.add(session("insert beside a concurrently deleted character", 2,
                insert(0, 0, "abc"), receiveAll(1), delete(0, 1, 1), insert(1, 2, "X")));
        vectors.add(session("insert into the middle of a run", 2,
                insert(0, 0, "abcd"), receiveAll(1), insert(1, 2, "X")));
        vectors.add(session("replica order in the low half of the UUID", 3,
                insert(1, 0, "1"), insert(2, 0, "2"), insert(0, 0, "0")));
        vectors.add(session("characters outside the basic plane", 2,
                insert(0, 0, "a😀b"), receiveAll(1), insert(1, 2, "-"), delete(0, 1, 1)));
        vectors.add(session("empty document", 2));
        vectors.add(largeCounters());

        Random random = new Random(20261216);
        for (int i = 0; i < RANDOM_CASES; i++) {
            Step[] steps = new Step[1 + random.nextInt(40)];
            for (int s = 0; s < steps.length; s++) {
                steps[s] = randomStep(random);
            }
            vectors.add(session("random " + i, 2 + random.nextInt(4), steps));
        }
        StringBuilder out = new StringBuilder("[\n");
        for (int i = 0; i < vectors.size(); i++) {
            out.append(JSON.writeValueAsString(vectors.get(i)));
            out.append(i + 1 < vectors.size() ? ",\n" : "\n]\n");
        }
        return out.toString();
    }

    /** JavaScript bitwise operators work on 32 bits, so larger counters need their own case. */
    private static ObjectNode largeCounters() {
        ReplicaId a = History.replicaIds(2).get(0);
        ReplicaId b = History.replicaIds(2).get(1);
        ElementId first = new ElementId(1L << 31, a);
        ElementId second = new ElementId((1L << 32) + 1, b);
        ElementId last = new ElementId(ElementId.MAX_COUNTER, a);
        return vector("counters beyond 32 bits", 2, List.of(
                new Insert(first, ElementId.ROOT, "x"),
                new Insert(second, ElementId.ROOT, "yz"),
                new Insert(last, second, "!"),
                new Delete(List.of(new IdRange(second, 1)))), List.of());
    }

    private static ObjectNode session(String name, int replicas, Step... steps) {
        History history = History.play(replicas, List.of(steps));
        return vector(name, replicas, history.operations(), history.actions());
    }

    /** The expected document comes from the reference, not from the implementation under test. */
    private static ObjectNode vector(
            String name, int replicas, List<Operation> operations, List<Action> actions) {
        List<ReplicaId> ids = History.replicaIds(replicas);
        ObjectNode vector = JSON.createObjectNode().put("name", name);
        ArrayNode replicaNodes = vector.putArray("replicas");
        ids.forEach(id -> replicaNodes.add(id.toString()));
        ArrayNode operationNodes = vector.putArray("operations");
        operations.forEach(operation -> operationNodes.add(writeOperation(operation, ids)));
        ArrayNode session = vector.putArray("session");
        actions.forEach(action -> session.add(writeAction(action)));

        Random random = new Random(name.hashCode());
        ArrayNode schedules = vector.putArray("schedules");
        for (int i = 0; i < 3; i++) {
            List<Integer> indexes = new ArrayList<>(
                    IntStream.range(0, operations.size()).boxed().toList());
            indexes.addAll(History.shuffled(indexes, random).subList(0, operations.size() / 2));
            ArrayNode schedule = schedules.addArray();
            History.shuffled(indexes, random).forEach(schedule::add);
        }

        List<Element> document = ReferenceRga.documentOf(operations);
        StringBuilder text = new StringBuilder();
        ArrayNode elements = vector.putArray("elements");
        for (Element element : document) {
            elements.addArray()
                    .add(element.id().counter())
                    .add(ids.indexOf(element.id().replica()))
                    .add(element.deleted() ? -1 : element.codePoint());
            if (!element.deleted()) {
                text.appendCodePoint(element.codePoint());
            }
        }
        vector.put("text", text.toString());
        vector.put("snapshot", Base64.getEncoder().encodeToString(
                SnapshotCodec.encode(Replica.restore(OBSERVER, document))));
        return vector;
    }

    private static ObjectNode writeOperation(Operation operation, List<ReplicaId> ids) {
        ObjectNode node = JSON.createObjectNode();
        if (operation instanceof Insert insert) {
            node.put("type", "insert");
            node.putArray("id").add(insert.start().counter()).add(ids.indexOf(insert.start().replica()));
            if (insert.origin().equals(ElementId.ROOT)) {
                node.putNull("origin");
            } else {
                node.putArray("origin")
                        .add(insert.origin().counter())
                        .add(ids.indexOf(insert.origin().replica()));
            }
            return node.put("text", insert.text());
        }
        node.put("type", "delete");
        ArrayNode ranges = node.putArray("ranges");
        ((Delete) operation).targets().forEach(range -> ranges.addArray()
                .add(range.start().counter())
                .add(ids.indexOf(range.start().replica()))
                .add(range.length()));
        return node;
    }

    private static Operation readOperation(JsonNode node, List<ReplicaId> ids) {
        if (node.get("type").asString().equals("insert")) {
            JsonNode origin = node.get("origin");
            return new Insert(readId(node.get("id"), ids),
                    origin.isNull() ? ElementId.ROOT : readId(origin, ids),
                    node.get("text").asString());
        }
        List<IdRange> ranges = new ArrayList<>();
        node.get("ranges").forEach(
                range -> ranges.add(new IdRange(readId(range, ids), range.get(2).asInt())));
        return new Delete(ranges);
    }

    private static Element readElement(JsonNode node, List<ReplicaId> ids) {
        int codePoint = node.get(2).asInt();
        return new Element(readId(node, ids), Math.max(codePoint, 0), codePoint < 0);
    }

    private static ElementId readId(JsonNode node, List<ReplicaId> ids) {
        return new ElementId(node.get(0).asLong(), ids.get(node.get(1).asInt()));
    }

    private static ObjectNode writeAction(Action action) {
        ObjectNode node = JSON.createObjectNode().put("replica", action.replica());
        switch (action.kind()) {
            case INSERT -> node.put("do", "insert")
                    .put("at", action.position()).put("text", action.text());
            case DELETE -> node.put("do", "delete")
                    .put("at", action.position()).put("count", action.count());
            default -> node.put("do", "receive");
        }
        return node.put("op", action.operation());
    }

    private static Step randomStep(Random random) {
        int kind = random.nextInt(12);
        return new Step(
                kind < 5 ? Kind.INSERT
                        : kind < 7 ? Kind.DELETE
                        : kind < 11 ? Kind.RECEIVE_ONE : Kind.RECEIVE_ALL,
                random.nextInt(60), random.nextInt(10_000), random.nextInt(10_000),
                TEXTS.get(random.nextInt(TEXTS.size())));
    }

    private static Step insert(int replica, int position, String text) {
        return new Step(Kind.INSERT, replica, position, 0, text);
    }

    private static Step delete(int replica, int position, int count) {
        return new Step(Kind.DELETE, replica, position, count - 1, "");
    }

    private static Step receiveAll(int replica) {
        return new Step(Kind.RECEIVE_ALL, replica, 0, 0, "");
    }
}
