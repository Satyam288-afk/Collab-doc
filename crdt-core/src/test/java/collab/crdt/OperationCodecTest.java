package collab.crdt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import collab.crdt.History.Step;
import java.util.Arrays;
import java.util.List;
import java.util.random.RandomGenerator;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class OperationCodecTest {

    private static final ReplicaId A = ReplicaId.parse("01010101-0101-0101-0101-010101010101");
    private static final ReplicaId B = ReplicaId.parse("02020202-0202-0202-0202-020202020202");

    @Property(tries = 2_000, edgeCases = EdgeCasesMode.NONE)
    void everyOperationSurvivesARoundTrip(
            @ForAll @IntRange(min = 2, max = 5) int replicas,
            @ForAll("steps") List<Step> steps) throws OperationFormatException {
        History history = History.play(replicas, steps);
        for (History.Edit edit : history.edits()) {
            ReplicaId author = History.replicaIds(replicas).get(edit.author());
            byte[] bytes = OperationCodec.encode(edit.operation(), author);
            assertEquals(edit.operation(), OperationCodec.decode(bytes, author));
        }
    }

    @Provide
    Arbitrary<List<Step>> steps() {
        return History.anyStep().list().ofMinSize(1).ofMaxSize(40);
    }

    /** Stored logs depend on these exact bytes, so a change here needs a new type number. */
    @Test
    void formatIsExactlyAsDocumented() {
        assertArrayEquals(new byte[] {1, 0, 1, 0, 2, 'h', 'i'},
                OperationCodec.encode(new Insert(id(1, A), ElementId.ROOT, "hi"), A));
        assertArrayEquals(new byte[] {1, 0, 3, 2, 0, 1, '!'},
                OperationCodec.encode(new Insert(id(3, A), id(2, A), "!"), A));
        assertArrayEquals(
                new byte[] {2, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 5, 1, 3, 1, 0, 1},
                OperationCodec.encode(
                        new Delete(List.of(new IdRange(id(5, B), 3), new IdRange(id(1, A), 1))), A));
    }

    @Test
    void refusesAnInsertFromSomeoneElse() {
        Insert insert = new Insert(id(1, A), ElementId.ROOT, "x");
        assertThrows(IllegalArgumentException.class, () -> OperationCodec.encode(insert, B));
    }

    @Test
    void malformedBytesGiveOnlyTheCheckedException() {
        byte[] good = OperationCodec.encode(new Delete(List.of(new IdRange(id(5, B), 3))), A);
        for (int length = 0; length < good.length; length++) {
            byte[] truncated = Arrays.copyOf(good, length);
            assertThrows(OperationFormatException.class, () -> OperationCodec.decode(truncated, A));
        }
        for (byte[] bad : List.of(
                new byte[] {3, 0},                                  // unknown type
                new byte[] {1, 0, 1, 0, 1, 'a', 'b'},               // trailing byte
                new byte[] {1, 0, 1, 1, 0, 1, 'a'},                 // origin not older than insert
                new byte[] {1, 0, 2, 1, 1, 1, 'a'},                 // unknown replica index
                new byte[] {2, 0, 1, 1, 0, 0},                      // empty range
                new byte[] {2, 0, 0})) {                            // no ranges
            assertThrows(OperationFormatException.class, () -> OperationCodec.decode(bad, A));
        }
    }

    /** There is no checksum, so damage may go unnoticed, but it must never crash the decoder. */
    @Test
    void randomBytesNeverEscapeTheCheckedException() {
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        for (int i = 0; i < 100_000; i++) {
            byte[] bytes = new byte[1 + random.nextInt(30)];
            random.nextBytes(bytes);
            bytes[0] = (byte) (1 + random.nextInt(2));
            bytes[bytes.length > 1 ? 1 : 0] &= 1;
            try {
                OperationCodec.decode(bytes, A);
            } catch (OperationFormatException expected) {
                continue;
            }
        }
    }

    private static ElementId id(long counter, ReplicaId replica) {
        return new ElementId(counter, replica);
    }
}
