package collab.crdt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Tuple;

/**
 * Several replicas editing one document. Every edit is made through {@link Replica} against what
 * its author could see at that moment, so each history is one that real users could produce.
 */
final class History {

    enum Kind { INSERT, DELETE, RECEIVE_ONE, RECEIVE_ALL }

    /** Numbers are reduced modulo whatever is valid when the step runs, so any step list is playable. */
    record Step(Kind kind, int replica, int where, int amount, String text) {
    }

    /**
     * What a replica actually did, with the step's numbers resolved. {@code operation} is an index
     * into {@link #operations()}; {@code position}, {@code count} and {@code text} apply to edits.
     */
    record Action(Kind kind, int replica, int operation, int position, int count, String text) {
    }

    /** {@code seen} holds every element the author had when it made the edit. */
    record Edit(Operation operation, int author, Set<ElementId> seen) {
    }

    /** Pairs fall on both sides of the signed/unsigned boundary, in the high and the low half. */
    private static final List<ReplicaId> IDS = List.of(
            ReplicaId.parse("7fffffff-0000-4000-8000-000000000000"),
            ReplicaId.parse("80000000-0000-4000-8000-000000000000"),
            ReplicaId.parse("80000000-0000-4000-7fff-000000000000"),
            ReplicaId.parse("00000000-0000-4000-8000-000000000001"),
            ReplicaId.parse("ffffffff-ffff-4fff-bfff-ffffffffffff"));

    private final List<Replica> authors = new ArrayList<>();
    private final List<Edit> edits = new ArrayList<>();
    private final List<Action> actions = new ArrayList<>();
    private final List<String> misplaced = new ArrayList<>();

    static List<ReplicaId> replicaIds(int count) {
        return IDS.subList(0, count);
    }

    private History(int replicas) {
        replicaIds(replicas).forEach(id -> authors.add(new Replica(id)));
    }

    static Arbitrary<Step> anyStep() {
        Arbitrary<Kind> kinds = Arbitraries.frequency(
                Tuple.of(5, Kind.INSERT),
                Tuple.of(2, Kind.DELETE),
                Tuple.of(4, Kind.RECEIVE_ONE),
                Tuple.of(1, Kind.RECEIVE_ALL));
        Arbitrary<Integer> replica = Arbitraries.integers().between(0, 59);
        Arbitrary<Integer> number = Arbitraries.integers().between(0, 9_999);
        Arbitrary<String> text = Arbitraries.of("a", "b", "c", "de", "fgh", "😀");
        return Combinators.combine(kinds, replica, number, number, text).as(Step::new);
    }

    static History play(int replicas, List<Step> steps) {
        History history = new History(replicas);
        steps.forEach(history::play);
        return history;
    }

    private void play(Step step) {
        int author = step.replica() % authors.size();
        Replica replica = authors.get(author);
        switch (step.kind()) {
            case INSERT -> {
                int position = step.where() % (replica.length() + 1);
                List<Element> before = replica.elements();
                Insert insert = replica.insertLocal(position, step.text());
                record(insert, author, before);
                actions.add(new Action(Kind.INSERT, author, edits.size() - 1, position, 0, step.text()));
                checkPlacement(position, insert, before, replica);
            }
            case DELETE -> {
                if (replica.length() > 0) {
                    int position = step.where() % replica.length();
                    int count = 1 + step.amount() % (replica.length() - position);
                    List<Element> before = replica.elements();
                    record(replica.deleteLocal(position, count), author, before);
                    actions.add(new Action(Kind.DELETE, author, edits.size() - 1, position, count, ""));
                }
            }
            case RECEIVE_ONE -> {
                if (!edits.isEmpty()) {
                    receive(author, step.where() % edits.size());
                }
            }
            case RECEIVE_ALL -> {
                List<Integer> indexes = IntStream.range(0, edits.size()).boxed().toList();
                shuffled(indexes, new Random(step.where())).forEach(index -> receive(author, index));
            }
        }
    }

    private void receive(int replica, int operation) {
        authors.get(replica).receive(edits.get(operation).operation());
        actions.add(new Action(Kind.RECEIVE_ONE, replica, operation, 0, 0, ""));
    }

    private void record(Operation operation, int author, List<Element> before) {
        Set<ElementId> seen = new HashSet<>();
        before.forEach(element -> seen.add(element.id()));
        edits.add(new Edit(operation, author, seen));
    }

    /** The author must see the old visible text with the new characters exactly at the cursor. */
    private void checkPlacement(int position, Insert insert, List<Element> before, Replica replica) {
        List<ElementId> expected = visible(before);
        expected.addAll(position, ReferenceRga.createdBy(insert));
        if (!expected.equals(visible(replica.elements()))) {
            misplaced.add(insert + " at " + position + " gave " + replica.text());
        }
    }

    private static List<ElementId> visible(List<Element> elements) {
        List<ElementId> ids = new ArrayList<>();
        elements.stream().filter(element -> !element.deleted()).forEach(e -> ids.add(e.id()));
        return ids;
    }

    static <T> List<T> shuffled(List<T> items, Random random) {
        List<T> copy = new ArrayList<>(items);
        Collections.shuffle(copy, random);
        return copy;
    }

    /** Every operation in random order, with roughly half of them repeated at random points. */
    List<Operation> unreliableSchedule(Random random) {
        List<Operation> schedule = operations();
        for (Operation operation : operations()) {
            if (random.nextBoolean()) {
                schedule.add(operation);
            }
        }
        return shuffled(schedule, random);
    }

    List<Operation> operations() {
        List<Operation> operations = new ArrayList<>();
        edits.forEach(edit -> operations.add(edit.operation()));
        return operations;
    }

    List<Edit> edits() {
        return edits;
    }

    List<Action> actions() {
        return actions;
    }

    List<Replica> authors() {
        return authors;
    }

    List<String> misplaced() {
        return misplaced;
    }

    /** Two authors inserted after the same character, neither having seen the other's insert. */
    boolean hasConcurrentInsertsAtSameOrigin() {
        for (Edit a : edits) {
            for (Edit b : edits) {
                if (a.author() < b.author()
                        && a.operation() instanceof Insert first
                        && b.operation() instanceof Insert second
                        && first.origin().equals(second.origin())
                        && !a.seen().contains(second.start())
                        && !b.seen().contains(first.start())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** One author deleted a character while another, unaware, inserted after it. */
    boolean hasInsertAfterConcurrentlyDeletedCharacter() {
        for (Edit a : edits) {
            for (Edit b : edits) {
                if (a.operation() instanceof Insert insert
                        && b.operation() instanceof Delete delete
                        && a.author() != b.author()
                        && !b.seen().contains(insert.start())
                        && ReferenceRga.targetsOf(delete).contains(insert.origin())) {
                    return true;
                }
            }
        }
        return false;
    }
}
