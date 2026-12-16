package collab.crdt;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Building blocks shared by the binary formats. Numbers are unsigned LEB128 varints. Readers throw
 * IllegalArgumentException, BufferUnderflowException or CharacterCodingException on bad input.
 */
final class Binary {

    static final int UUID_BYTES = 16;

    private Binary() {
    }

    static void writeVarint(ByteArrayOutputStream out, long value) {
        long rest = value;
        while (rest > 0x7F) {
            out.write((int) (rest & 0x7F) | 0x80);
            rest >>>= 7;
        }
        out.write((int) rest);
    }

    static long readVarint(ByteBuffer in) {
        long value = 0;
        for (int shift = 0; shift < 56; shift += 7) {
            byte next = in.get();
            value |= (next & 0x7FL) << shift;
            if (next >= 0) {
                return value;
            }
        }
        throw new IllegalArgumentException("number too long");
    }

    /** Bounding the count by the bytes left stops a bad value from allocating a huge array. */
    static int readCount(ByteBuffer in, int minimumBytesEach) {
        long count = readVarint(in);
        require(count <= in.remaining() / minimumBytesEach, "count " + count + " exceeds the data");
        return (int) count;
    }

    static int readPositiveInt(ByteBuffer in) {
        long value = readVarint(in);
        require(value >= 1 && value <= Integer.MAX_VALUE, "length out of range: " + value);
        return (int) value;
    }

    static void writeReplicaId(ByteArrayOutputStream out, ReplicaId id) {
        out.writeBytes(ByteBuffer.allocate(UUID_BYTES)
                .putLong(id.value().getMostSignificantBits())
                .putLong(id.value().getLeastSignificantBits())
                .array());
    }

    static ReplicaId readReplicaId(ByteBuffer in) {
        return new ReplicaId(new UUID(in.getLong(), in.getLong()));
    }

    static void writeText(ByteArrayOutputStream out, CharSequence text) {
        byte[] utf8 = text.toString().getBytes(StandardCharsets.UTF_8);
        writeVarint(out, utf8.length);
        out.writeBytes(utf8);
    }

    static String readText(ByteBuffer in) throws CharacterCodingException {
        int length = readCount(in, 1);
        ByteBuffer utf8 = in.slice(in.position(), length);
        in.position(in.position() + length);
        return StandardCharsets.UTF_8.newDecoder().decode(utf8).toString();
    }

    static void requireEnd(ByteBuffer in) {
        require(!in.hasRemaining(), in.remaining() + " unexpected trailing bytes");
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
