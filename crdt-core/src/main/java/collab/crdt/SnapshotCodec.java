package collab.crdt;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.zip.CRC32;

/**
 * Converts a replica's full state, deleted elements included, to bytes and back.
 *
 * <pre>
 * "RGA" version                         4 bytes
 * replicaCount, then 16 bytes each      in order of first appearance in the document
 * runCount, then for each run:          replicaIndex * 2 + (deleted ? 1 : 0), startCounter, length
 * textLength, text                      UTF-8 of all visible runs, joined
 * CRC-32 of everything above            4 bytes, big-endian
 * </pre>
 *
 * <p>Numbers are unsigned LEB128 varints. A run is a maximal stretch of neighbouring elements with
 * one replica, consecutive counters and the same deleted flag. Equal states therefore always give
 * equal bytes, so hashes of snapshots can be compared to detect divergence.
 */
public final class SnapshotCodec {

    private static final byte[] MAGIC = {'R', 'G', 'A'};
    private static final int VERSION = 1;
    private static final int CRC_BYTES = 4;

    private record Run(int replicaIndex, boolean deleted, long startCounter, int length) {
    }

    private SnapshotCodec() {
    }

    /** @throws IllegalStateException if operations are still waiting, since they would be lost */
    public static byte[] encode(Replica replica) {
        if (replica.pendingCount() > 0) {
            throw new IllegalStateException(
                    replica.pendingCount() + " operations are waiting for missing characters");
        }
        Map<ReplicaId, Integer> replicaIndex = new LinkedHashMap<>();
        List<Run> runs = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        collect(replica.elements(), replicaIndex, runs, text);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(MAGIC);
        out.write(VERSION);
        Binary.writeVarint(out, replicaIndex.size());
        for (ReplicaId id : replicaIndex.keySet()) {
            Binary.writeReplicaId(out, id);
        }
        Binary.writeVarint(out, runs.size());
        for (Run run : runs) {
            Binary.writeVarint(out, run.replicaIndex() * 2L + (run.deleted() ? 1 : 0));
            Binary.writeVarint(out, run.startCounter());
            Binary.writeVarint(out, run.length());
        }
        Binary.writeText(out, text);
        out.writeBytes(ByteBuffer.allocate(CRC_BYTES)
                .putInt(crcOf(out.toByteArray(), out.size()))
                .array());
        return out.toByteArray();
    }

    private static void collect(
            List<Element> elements,
            Map<ReplicaId, Integer> replicaIndex,
            List<Run> runs,
            StringBuilder text) {
        int from = 0;
        for (int i = 0; i < elements.size(); i++) {
            Element element = elements.get(i);
            if (!element.deleted()) {
                text.appendCodePoint(element.codePoint());
            }
            if (i + 1 == elements.size() || !continues(element, elements.get(i + 1))) {
                ElementId start = elements.get(from).id();
                Integer known = replicaIndex.putIfAbsent(start.replica(), replicaIndex.size());
                int index = known != null ? known : replicaIndex.size() - 1;
                runs.add(new Run(index, element.deleted(), start.counter(), i + 1 - from));
                from = i + 1;
            }
        }
    }

    private static boolean continues(Element element, Element next) {
        return next.deleted() == element.deleted() && next.id().follows(element.id());
    }

    /** Restores the state under {@code id}, which must be a fresh ID if the replica will write. */
    public static Replica decode(byte[] snapshot, ReplicaId id) throws SnapshotFormatException {
        int contentLength = snapshot.length - CRC_BYTES;
        if (contentLength < MAGIC.length + 1) {
            throw new SnapshotFormatException("too short: " + snapshot.length + " bytes");
        }
        ByteBuffer in = ByteBuffer.wrap(snapshot, 0, contentLength);
        for (byte expected : MAGIC) {
            if (in.get() != expected) {
                throw new SnapshotFormatException("not a snapshot");
            }
        }
        int version = in.get();
        if (version != VERSION) {
            throw new SnapshotFormatException("unsupported version " + version);
        }
        if (ByteBuffer.wrap(snapshot).getInt(contentLength) != crcOf(snapshot, contentLength)) {
            throw new SnapshotFormatException("checksum mismatch");
        }
        try {
            return Replica.restore(id, readElements(in));
        } catch (BufferUnderflowException | CharacterCodingException | IllegalArgumentException e) {
            throw new SnapshotFormatException("malformed content: " + e.getMessage(), e);
        }
    }

    private static List<Element> readElements(ByteBuffer in) throws CharacterCodingException {
        ReplicaId[] replicas = new ReplicaId[Binary.readCount(in, Binary.UUID_BYTES)];
        for (int i = 0; i < replicas.length; i++) {
            replicas[i] = Binary.readReplicaId(in);
        }
        Run[] runs = new Run[Binary.readCount(in, 3)];
        for (int i = 0; i < runs.length; i++) {
            long header = Binary.readVarint(in);
            int index = Math.toIntExact(Math.min(header / 2, Integer.MAX_VALUE));
            Binary.require(index < replicas.length, "unknown replica index " + index);
            long start = Binary.readVarint(in);
            Binary.require(start >= 1, "counter 0 is reserved");
            runs[i] = new Run(index, header % 2 == 1, start, Binary.readPositiveInt(in));
        }
        PrimitiveIterator.OfInt text = Binary.readText(in).codePoints().iterator();
        Binary.requireEnd(in);

        List<Element> elements = new ArrayList<>();
        for (Run run : runs) {
            ElementId start = new ElementId(run.startCounter(), replicas[run.replicaIndex()]);
            for (int i = 0; i < run.length(); i++) {
                Binary.require(run.deleted() || text.hasNext(), "text is shorter than its runs");
                elements.add(new Element(
                        start.plus(i), run.deleted() ? 0 : text.nextInt(), run.deleted()));
            }
        }
        Binary.require(!text.hasNext(), "text is longer than its runs");
        return elements;
    }

    private static int crcOf(byte[] bytes, int length) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }
}
