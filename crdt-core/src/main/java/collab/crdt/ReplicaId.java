package collab.crdt;

import java.util.Objects;
import java.util.UUID;

/**
 * Identifies one editing session. Two live writers must never share a ReplicaId.
 *
 * <p>The order equals the order of the canonical lowercase text, so a JavaScript client comparing
 * strings agrees with it. {@link UUID#compareTo} does not: it compares the halves as signed longs.
 */
public record ReplicaId(UUID value) implements Comparable<ReplicaId> {

    public ReplicaId {
        Objects.requireNonNull(value, "value");
    }

    public static ReplicaId random() {
        return new ReplicaId(UUID.randomUUID());
    }

    /** Accepts only canonical lowercase text, because {@link UUID#fromString} also accepts shorthand. */
    public static ReplicaId parse(String text) {
        UUID uuid = UUID.fromString(text);
        if (!uuid.toString().equals(text)) {
            throw new IllegalArgumentException("not a canonical lowercase UUID: " + text);
        }
        return new ReplicaId(uuid);
    }

    @Override
    public int compareTo(ReplicaId other) {
        int high = Long.compareUnsigned(
                value.getMostSignificantBits(), other.value.getMostSignificantBits());
        return high != 0
                ? high
                : Long.compareUnsigned(
                        value.getLeastSignificantBits(), other.value.getLeastSignificantBits());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
