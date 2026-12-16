package collab.crdt;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.List;

/**
 * Converts one operation to bytes and back, for the operation log.
 *
 * <pre>
 * type                                  1 = insert, 2 = delete
 * otherReplicaCount, 16 bytes each      replicas mentioned, except the author
 * insert: startCounter, originCounter, originReplicaIndex, textLength, text
 * delete: rangeCount, then for each range: startCounter, replicaIndex, length
 * </pre>
 *
 * <p>Replica index 0 is the author, who is stored next to the bytes and not in them; typing after
 * your own text is by far the most common edit. An origin counter of 0 means the document start
 * and has no replica index. Numbers are varints.
 */
public final class OperationCodec {

    private static final int INSERT = 1;
    private static final int DELETE = 2;

    private OperationCodec() {
    }

    public static byte[] encode(Operation operation, ReplicaId author) {
        List<ReplicaId> replicas = new ArrayList<>(List.of(author));
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (operation instanceof Insert insert) {
            if (!insert.start().replica().equals(author)) {
                throw new IllegalArgumentException("insert was not created by " + author);
            }
            Binary.writeVarint(body, insert.start().counter());
            Binary.writeVarint(body, insert.origin().counter());
            if (!insert.origin().equals(ElementId.ROOT)) {
                Binary.writeVarint(body, indexOf(insert.origin().replica(), replicas));
            }
            Binary.writeText(body, insert.text());
        } else {
            List<IdRange> targets = ((Delete) operation).targets();
            Binary.writeVarint(body, targets.size());
            for (IdRange range : targets) {
                Binary.writeVarint(body, range.start().counter());
                Binary.writeVarint(body, indexOf(range.start().replica(), replicas));
                Binary.writeVarint(body, range.length());
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(operation instanceof Insert ? INSERT : DELETE);
        Binary.writeVarint(out, replicas.size() - 1L);
        replicas.subList(1, replicas.size()).forEach(id -> Binary.writeReplicaId(out, id));
        out.writeBytes(body.toByteArray());
        return out.toByteArray();
    }

    private static int indexOf(ReplicaId id, List<ReplicaId> replicas) {
        int index = replicas.indexOf(id);
        if (index < 0) {
            replicas.add(id);
            return replicas.size() - 1;
        }
        return index;
    }

    public static Operation decode(byte[] bytes, ReplicaId author) throws OperationFormatException {
        try {
            ByteBuffer in = ByteBuffer.wrap(bytes);
            int type = in.get();
            ReplicaId[] replicas = new ReplicaId[1 + Binary.readCount(in, Binary.UUID_BYTES)];
            replicas[0] = author;
            for (int i = 1; i < replicas.length; i++) {
                replicas[i] = Binary.readReplicaId(in);
            }
            Operation operation = switch (type) {
                case INSERT -> readInsert(in, replicas);
                case DELETE -> readDelete(in, replicas);
                default -> throw new IllegalArgumentException("unknown type " + type);
            };
            Binary.requireEnd(in);
            return operation;
        } catch (BufferUnderflowException | CharacterCodingException | IllegalArgumentException e) {
            throw new OperationFormatException(e);
        }
    }

    private static Insert readInsert(ByteBuffer in, ReplicaId[] replicas)
            throws CharacterCodingException {
        ElementId start = new ElementId(Binary.readVarint(in), replicas[0]);
        long originCounter = Binary.readVarint(in);
        ElementId origin = originCounter == 0
                ? ElementId.ROOT
                : new ElementId(originCounter, readReplica(in, replicas));
        return new Insert(start, origin, Binary.readText(in));
    }

    private static Delete readDelete(ByteBuffer in, ReplicaId[] replicas) {
        int count = Binary.readCount(in, 3);
        List<IdRange> ranges = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long counter = Binary.readVarint(in);
            ElementId start = new ElementId(counter, readReplica(in, replicas));
            ranges.add(new IdRange(start, Binary.readPositiveInt(in)));
        }
        return new Delete(ranges);
    }

    private static ReplicaId readReplica(ByteBuffer in, ReplicaId[] replicas) {
        long index = Binary.readVarint(in);
        Binary.require(index < replicas.length, "unknown replica index " + index);
        return replicas[(int) index];
    }
}
