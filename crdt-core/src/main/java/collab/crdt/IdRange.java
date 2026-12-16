package collab.crdt;

import java.util.Objects;

/** {@code length} consecutive counters of one replica, beginning at {@code start}. */
public record IdRange(ElementId start, int length) {

    public IdRange {
        Objects.requireNonNull(start, "start");
        if (start.counter() < 1) {
            throw new IllegalArgumentException("range must start at a character: " + start);
        }
        if (length < 1) {
            throw new IllegalArgumentException("length must be positive: " + length);
        }
        start.plus(length - 1L);
    }
}
