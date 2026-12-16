package collab.crdt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import collab.crdt.History.Step;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

/** Property numbers refer to section 8.2 of docs/ARCHITECTURE.md. */
class SnapshotPropertyTest {

    private static final int TRIES = 10_000;
    private static final ReplicaId OBSERVER =
            ReplicaId.parse("12345678-0000-4000-8000-000000000000");
    private static final ReplicaId RESTORED =
            ReplicaId.parse("9abcdef0-0000-4000-8000-000000000000");

    /** Operations are in creation order, so every prefix is causally closed, like the server log. */
    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p4_snapshotPlusRemainingOperationsEqualsFullReplay(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) throws SnapshotFormatException {
        List<Operation> log = History.play(replicas, steps).operations();
        Random random = new Random(seed);
        List<Element> expected = deliver(log).elements();

        int cut = random.nextInt(log.size() + 1);
        Replica restored = copy(deliver(log.subList(0, cut)), RESTORED);
        List<Operation> late = new ArrayList<>(log.subList(cut, log.size()));
        late.addAll(History.shuffled(log, random).subList(0, log.size() / 2));
        History.shuffled(late, random).forEach(restored::receive);

        assertEquals(expected, restored.elements());
        assertEquals(0, restored.pendingCount());
    }

    /** Compaction builds each snapshot from the one before, so errors must not accumulate. */
    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p4_chainOfSnapshotsEqualsFullReplay(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps) throws SnapshotFormatException {
        List<Operation> log = History.play(replicas, steps).operations();
        Replica replica = new Replica(OBSERVER);
        for (Operation operation : log) {
            replica = copy(replica, OBSERVER);
            replica.receive(operation);
        }
        assertEquals(ReferenceRga.documentOf(log), replica.elements());
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p5_restoredReplicaBehavesLikeTheOriginal(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) throws SnapshotFormatException {
        Replica original = deliver(History.play(replicas, steps).operations());
        Replica restored = copy(original, OBSERVER);
        assertEquals(original.elements(), restored.elements());
        assertEquals(original.text(), restored.text());
        assertEquals(original.length(), restored.length());

        Random random = new Random(seed);
        for (int i = 0; i < 5; i++) {
            int position = random.nextInt(original.length() + 1);
            assertEquals(original.insertLocal(position, "new"), restored.insertLocal(position, "new"));
            int from = random.nextInt(original.length());
            assertEquals(original.deleteLocal(from, 1), restored.deleteLocal(from, 1));
        }
        assertEquals(original.elements(), restored.elements());
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p5_equalStatesGiveEqualBytesWhateverTheDeliveryOrder(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Random random = new Random(seed);
        assertArrayEquals(
                SnapshotCodec.encode(deliver(history.unreliableSchedule(random))),
                SnapshotCodec.encode(deliver(history.unreliableSchedule(random))));
    }

    @Provide
    Arbitrary<List<Step>> steps() {
        return History.anyStep().list().ofMinSize(1).ofMaxSize(40);
    }

    private static Replica copy(Replica replica, ReplicaId id) throws SnapshotFormatException {
        return SnapshotCodec.decode(SnapshotCodec.encode(replica), id);
    }

    private static Replica deliver(List<Operation> operations) {
        Replica replica = new Replica(OBSERVER);
        operations.forEach(replica::receive);
        return replica;
    }
}
