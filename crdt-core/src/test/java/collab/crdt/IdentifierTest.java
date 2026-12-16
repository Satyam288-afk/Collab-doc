package collab.crdt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

class IdentifierTest {

    private static final ReplicaId LOW = ReplicaId.parse("7fffffff-0000-4000-8000-000000000000");
    private static final ReplicaId HIGH = ReplicaId.parse("80000000-0000-4000-8000-000000000000");

    @Test
    void replicaOrderIsUnsignedUnlikeUuidCompareTo() {
        assertTrue(LOW.compareTo(HIGH) < 0);
        assertTrue(LOW.value().compareTo(HIGH.value()) > 0);
    }

    @Property
    void replicaOrderEqualsCanonicalTextOrder(
            @ForAll long high1, @ForAll long low1, @ForAll long high2, @ForAll long low2,
            @ForAll boolean sameHigh) {
        ReplicaId a = new ReplicaId(new UUID(high1, low1));
        ReplicaId b = new ReplicaId(new UUID(sameHigh ? high1 : high2, low2));
        assertEquals(
                Integer.signum(a.toString().compareTo(b.toString())),
                Integer.signum(a.compareTo(b)));
    }

    @Test
    void parseRejectsNonCanonicalText() {
        assertThrows(IllegalArgumentException.class, () -> ReplicaId.parse("1-1-1-1-1"));
        assertThrows(IllegalArgumentException.class,
                () -> ReplicaId.parse("ABCDEF00-0000-4000-8000-000000000000"));
    }

    @Test
    void counterOutranksReplica() {
        assertTrue(new ElementId(2, LOW).compareTo(new ElementId(1, HIGH)) > 0);
        assertTrue(new ElementId(1, LOW).compareTo(new ElementId(1, HIGH)) < 0);
        assertEquals(0, new ElementId(1, LOW).compareTo(new ElementId(1, LOW)));
    }

    @Test
    void countersStayWithinJavaScriptSafeIntegers() {
        ElementId last = new ElementId(ElementId.MAX_COUNTER, LOW);
        assertEquals(9007199254740991L, last.counter());
        assertThrows(IllegalArgumentException.class, () -> last.plus(1));
        assertThrows(IllegalArgumentException.class, () -> new ElementId(-1, LOW));
        assertThrows(IllegalArgumentException.class, () -> new Insert(last, ElementId.ROOT, "ab"));
        assertThrows(IllegalArgumentException.class, () -> new IdRange(last, 2));
    }

    @Test
    void malformedOperationsCannotBeBuilt() {
        ElementId one = new ElementId(1, LOW);
        assertThrows(IllegalArgumentException.class, () -> new Insert(one, ElementId.ROOT, ""));
        assertThrows(IllegalArgumentException.class, () -> new Insert(one, one, "a"));
        assertThrows(IllegalArgumentException.class,
                () -> new Insert(one, new ElementId(5, HIGH), "a"));
        assertThrows(IllegalArgumentException.class, () -> new Insert(one, ElementId.ROOT, "\uD83D"));
        assertThrows(IllegalArgumentException.class, () -> new Insert(one, ElementId.ROOT, "\uDE00"));
        assertThrows(IllegalArgumentException.class, () -> new Delete(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new IdRange(one, 0));
        assertThrows(IllegalArgumentException.class, () -> new IdRange(ElementId.ROOT, 1));
    }
}
