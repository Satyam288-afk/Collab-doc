package collab.crdt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.crdt.History.Step;
import collab.crdt.Replica.ReceiveResult;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.statistics.Statistics;

/** Property numbers refer to section 8.2 of docs/ARCHITECTURE.md. */
class ConvergencePropertyTest {

    private static final int TRIES = 10_000;
    private static final ReplicaId OBSERVER =
            ReplicaId.parse("12345678-0000-4000-8000-000000000000");

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p1_everyDeliveryScheduleGivesTheSameState(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Random random = new Random(seed);
        List<Element> expected = deliver(history.unreliableSchedule(random)).elements();

        for (int i = 0; i < 3; i++) {
            assertEquals(expected, deliver(history.unreliableSchedule(random)).elements());
        }
        for (Replica author : history.authors()) {
            history.unreliableSchedule(random).forEach(author::receive);
            assertEquals(expected, author.elements());
        }
        reportDistribution(history);
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p2_stateEqualsTheReferenceImplementation(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Replica replica = deliver(history.unreliableSchedule(new Random(seed)));
        List<Element> expected = ReferenceRga.documentOf(history.operations());

        assertEquals(expected, replica.elements());
        assertEquals(textOf(expected), replica.text());
        assertEquals(textOf(expected).codePoints().count(), replica.length());
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p3_redeliveringEverythingChangesNothing(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Random random = new Random(seed);
        Replica replica = deliver(History.shuffled(history.operations(), random));
        List<Element> before = replica.elements();

        for (Operation operation : History.shuffled(history.operations(), random)) {
            assertEquals(ReceiveResult.DUPLICATE, replica.receive(operation));
        }
        assertEquals(before, replica.elements());
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p6_elementsNeverMoveDisappearOrReturnFromDeletion(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Replica replica = new Replica(OBSERVER);
        List<Element> before = replica.elements();
        for (Operation operation : history.unreliableSchedule(new Random(seed))) {
            replica.receive(operation);
            List<Element> after = replica.elements();
            assertPreserved(before, after);
            before = after;
        }
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p7_partialDeliveryAppliesExactlyWhatItsDependenciesAllow(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Random random = new Random(seed);
        List<Operation> schedule = history.unreliableSchedule(random);
        int cut = random.nextInt(schedule.size() + 1);
        List<Operation> delivered = schedule.subList(0, cut);

        Replica replica = deliver(delivered);
        Set<Operation> applicable = ReferenceRga.applicable(delivered);
        int waiting = new HashSet<>(delivered).size() - applicable.size();
        assertEquals(ReferenceRga.documentOf(applicable), replica.elements());
        assertEquals(waiting, replica.pendingCount());
        Statistics.label("operations waiting at the cut").collect(waiting > 0);
        Statistics.label("operations waiting at the cut")
                .coverage(c -> c.check(true).percentage(p -> p >= 35));

        schedule.subList(cut, schedule.size()).forEach(replica::receive);
        assertEquals(0, replica.pendingCount());
    }

    @Property(tries = TRIES, edgeCases = EdgeCasesMode.NONE)
    void p8_localTextLandsExactlyAtTheCursor(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps) {
        assertEquals(List.of(), History.play(replicas, steps).misplaced());
    }

    /** Fewer, longer sessions, to reach states that short histories cannot. */
    @Property(tries = 300, edgeCases = EdgeCasesMode.NONE)
    void longSessionsConvergeToTheReference(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("longSessions") List<Step> steps,
            @ForAll long seed) {
        History history = History.play(replicas, steps);
        Random random = new Random(seed);
        List<Element> expected = ReferenceRga.documentOf(history.operations());
        assertEquals(expected, deliver(history.unreliableSchedule(random)).elements());
        for (Replica author : history.authors()) {
            history.unreliableSchedule(random).forEach(author::receive);
            assertEquals(expected, author.elements());
            assertEquals(0, author.pendingCount());
        }
        assertEquals(List.of(), history.misplaced());
    }

    @Provide
    Arbitrary<List<Step>> steps() {
        return History.anyStep().list().ofMinSize(1).ofMaxSize(40);
    }

    @Provide
    Arbitrary<List<Step>> longSessions() {
        return History.anyStep().list().ofMinSize(300).ofMaxSize(600);
    }

    private static Replica deliver(List<Operation> operations) {
        Replica replica = new Replica(OBSERVER);
        operations.forEach(replica::receive);
        return replica;
    }

    private static String textOf(List<Element> elements) {
        StringBuilder text = new StringBuilder();
        elements.stream().filter(e -> !e.deleted()).forEach(e -> text.appendCodePoint(e.codePoint()));
        return text.toString();
    }

    private static void assertPreserved(List<Element> before, List<Element> after) {
        Iterator<Element> remaining = after.iterator();
        for (Element old : before) {
            Element match = null;
            while (match == null && remaining.hasNext()) {
                Element candidate = remaining.next();
                match = candidate.id().equals(old.id()) ? candidate : null;
            }
            assertTrue(match != null, () -> old + " moved or disappeared in " + after);
            assertTrue(match.deleted() || !old.deleted(), () -> old + " came back from deletion");
        }
    }

    /** Fails the build if the generator stops producing the cases that matter. */
    private static void reportDistribution(History history) {
        int size = history.operations().size();
        Statistics.label("operations").collect(
                size == 0 ? "0" : size < 5 ? "1-4" : size < 10 ? "5-9" : size < 20 ? "10-19" : "20+");
        requireAtLeast(70, "concurrent inserts at the same place",
                history.hasConcurrentInsertsAtSameOrigin());
        requireAtLeast(30, "insert after a concurrently deleted character",
                history.hasInsertAfterConcurrentlyDeletedCharacter());
    }

    private static void requireAtLeast(double percent, String label, boolean present) {
        Statistics.label(label).collect(present);
        Statistics.label(label).coverage(c -> c.check(true).percentage(p -> p >= percent));
    }
}
