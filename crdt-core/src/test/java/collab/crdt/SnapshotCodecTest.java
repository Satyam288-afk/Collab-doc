package collab.crdt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SnapshotCodecTest {

    private static final ReplicaId ALICE = ReplicaId.parse("7fffffff-0000-4000-8000-000000000000");
    private static final ReplicaId READER = ReplicaId.parse("12345678-0000-4000-8000-000000000000");

    private final Replica alice = new Replica(ALICE);

    private static Replica roundTrip(Replica replica) throws SnapshotFormatException {
        return SnapshotCodec.decode(SnapshotCodec.encode(replica), READER);
    }

    @Test
    void emptyDocument() throws SnapshotFormatException {
        Replica restored = roundTrip(alice);
        assertEquals("", restored.text());
        assertEquals(1, restored.insertLocal(0, "a").start().counter());
    }

    @Test
    void keepsTombstonesSoLateInsertsStillFindTheirPlace() throws SnapshotFormatException {
        Replica offline = new Replica(READER);
        offline.receive(alice.insertLocal(0, "abc"));
        Insert late = offline.insertLocal(2, "X");
        alice.deleteLocal(0, 3);

        Replica restored = roundTrip(alice);
        assertEquals(Replica.ReceiveResult.APPLIED, restored.receive(late));
        assertEquals("X", restored.text());
    }

    @Test
    void clockContinuesAboveDeletedCharacters() throws SnapshotFormatException {
        alice.insertLocal(0, "abc");
        alice.deleteLocal(0, 3);
        assertEquals(4, roundTrip(alice).insertLocal(0, "d").start().counter());
    }

    @Test
    void longRunsCostAlmostNothingBeyondTheirText() {
        int empty = SnapshotCodec.encode(alice).length;
        for (int i = 0; i < 1_000; i++) {
            alice.insertLocal(i, "x");
        }
        assertTrue(SnapshotCodec.encode(alice).length <= empty + 16 + 5 + 1 + 1_000);
        alice.deleteLocal(0, 1_000);
        assertTrue(SnapshotCodec.encode(alice).length <= empty + 16 + 5);
    }

    /** Numbers take another byte from 128, 16,384 and 2,097,152. */
    @ParameterizedTest
    @ValueSource(ints = {127, 128, 129, 16_383, 16_384, 2_097_151, 2_097_152})
    void numbersSurviveAtEveryVarintBoundary(int length) throws SnapshotFormatException {
        alice.insertLocal(0, "x".repeat(length));
        assertEquals(alice.elements(), roundTrip(alice).elements());
    }

    @Test
    void refusesToDropWaitingOperations() {
        alice.insertLocal(0, "a");
        Replica reader = new Replica(READER);
        reader.receive(alice.insertLocal(1, "b"));
        assertThrows(IllegalStateException.class, () -> SnapshotCodec.encode(reader));
    }

    @Test
    void everySingleByteChangeAndTruncationIsRejected() {
        alice.insertLocal(0, "héllo 😀");
        alice.deleteLocal(1, 2);
        byte[] good = SnapshotCodec.encode(alice);
        for (int i = 0; i < good.length; i++) {
            for (int flip = 1; flip < 256; flip++) {
                byte[] bad = good.clone();
                bad[i] ^= (byte) flip;
                assertThrows(SnapshotFormatException.class, () -> SnapshotCodec.decode(bad, READER));
            }
            byte[] truncated = Arrays.copyOf(good, i);
            assertThrows(SnapshotFormatException.class, () -> SnapshotCodec.decode(truncated, READER));
        }
    }

    @Test
    void unknownVersionIsNamedInTheError() {
        byte[] snapshot = SnapshotCodec.encode(alice);
        snapshot[3] = 2;
        Exception e = assertThrows(
                SnapshotFormatException.class, () -> SnapshotCodec.decode(snapshot, READER));
        assertEquals("unsupported version 2", e.getMessage());
    }

    @Test
    void formatIsExactlyAsDocumented() throws SnapshotFormatException {
        alice.insertLocal(0, "ab");
        alice.deleteLocal(1, 1);
        byte[] expected = withCrc(1, ALICE, 2, 0, 1, 1, 1, 2, 1, 1, 'a');
        assertArrayEquals(expected, SnapshotCodec.encode(alice));
        assertEquals(alice.elements(), SnapshotCodec.decode(expected, READER).elements());
    }

    /** The checksum is valid in each of these, so only the structural checks can reject them. */
    @Test
    void wellFormedChecksumDoesNotExcuseBadStructure() {
        List<byte[]> bad = List.of(
                withCrc(2, ALICE, 0, 0),                            // more replicas than bytes
                withCrc(1, ALICE, 0xFF, 0xFF, 0xFF, 0xFF, 0x07, 0), // 2^31 - 1 runs: must not allocate
                withCrc(1, ALICE, 1, 2, 1, 1, 1, 'a'),              // replica index out of range
                withCrc(1, ALICE, 1, 0, 0, 1, 1, 'a'),              // counter 0
                withCrc(1, ALICE, 1, 0, 1, 0, 0),                   // empty run
                withCrc(1, ALICE, 1, 1, 1, 0xFF, 0xFF, 0xFF, 0xFF, 0x7F, 0), // run length over int
                withCrc(1, ALICE, 2, 0, 1, 1, 0, 1, 1, 2, 'a', 'b'), // duplicate ID
                withCrc(1, ALICE, 1, 0, 1, 2, 1, 'a'),              // text too short
                withCrc(1, ALICE, 1, 0, 1, 1, 2, 'a', 'b'),         // text too long
                withCrc(1, ALICE, 1, 0, 1, 1, 1, 0xFF),             // invalid UTF-8
                withCrc(1, ALICE, 1, 0, 1, 1, 1, 'a', 'b'),         // trailing bytes
                withCrc(1, ALICE, 1, 0, 0x80),                      // ends inside a number
                withCrc(1, ALICE, 1, 0, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x7F, 1, 1, 'a'),
                withCrc(1, ALICE, 1, 0, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 1, 1, 1, 'a'));
        for (int i = 0; i < bad.size(); i++) {
            byte[] snapshot = bad.get(i);
            Exception e = assertThrows(SnapshotFormatException.class,
                    () -> SnapshotCodec.decode(snapshot, READER), "case " + i);
            assertTrue(e.getMessage().startsWith("malformed content"), "case " + i);
        }
    }

    private static byte[] withCrc(int replicas, ReplicaId id, int... rest) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("RGA".getBytes(StandardCharsets.US_ASCII));
        out.write(1);
        out.write(replicas);
        out.writeBytes(ByteBuffer.allocate(16)
                .putLong(id.value().getMostSignificantBits())
                .putLong(id.value().getLeastSignificantBits())
                .array());
        for (int value : rest) {
            out.write(value);
        }
        CRC32 crc = new CRC32();
        crc.update(out.toByteArray());
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
        return out.toByteArray();
    }
}
