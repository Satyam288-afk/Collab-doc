package collab.crdt;

import java.util.Objects;

/**
 * Inserts a run of text. Shorthand for one insert per code point: the first follows
 * {@code origin}, each later one follows the one before it, and counters are consecutive.
 */
public record Insert(ElementId start, ElementId origin, String text) implements Operation {

    public Insert {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(text, "text");
        if (text.isEmpty()) {
            throw new IllegalArgumentException("text must not be empty");
        }
        if (text.codePoints().anyMatch(Insert::isSurrogate)) {
            throw new IllegalArgumentException("text contains an unpaired surrogate");
        }
        if (start.counter() <= origin.counter()) {
            throw new IllegalArgumentException(
                    "counter must exceed the origin's: " + start + " after " + origin);
        }
        start.plus(text.codePointCount(0, text.length()) - 1L);
    }

    /** Number of characters, in code points. */
    public int length() {
        return text.codePointCount(0, text.length());
    }

    /** codePoints() joins valid pairs, so any surrogate it still reports is unpaired. */
    private static boolean isSurrogate(int codePoint) {
        return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
    }
}
