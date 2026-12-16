package collab.crdt;

import java.util.Objects;
import java.util.UUID;

/** The permanent name of one character: a Lamport counter, with the replica breaking ties. */
public record ElementId(long counter, ReplicaId replica) implements Comparable<ElementId> {

    /** Largest integer a JavaScript number holds exactly. */
    public static final long MAX_COUNTER = (1L << 53) - 1;

    /** Sentinel to the left of all text. Its counter 0 is never allocated to a character. */
    public static final ElementId ROOT = new ElementId(0, new ReplicaId(new UUID(0, 0)));

    public ElementId {
        Objects.requireNonNull(replica, "replica");
        if (counter < 0 || counter > MAX_COUNTER) {
            throw new IllegalArgumentException("counter out of range: " + counter);
        }
    }

    public ElementId plus(long offset) {
        return new ElementId(counter + offset, replica);
    }

    /** Whether this is the next counter of the same replica. */
    boolean follows(ElementId previous) {
        return replica.equals(previous.replica) && counter == previous.counter + 1;
    }

    @Override
    public int compareTo(ElementId other) {
        int byCounter = Long.compare(counter, other.counter);
        return byCounter != 0 ? byCounter : replica.compareTo(other.replica);
    }

    @Override
    public String toString() {
        return counter + "@" + replica;
    }
}
