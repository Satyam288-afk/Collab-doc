package collab.server.log;

import collab.crdt.Operation;
import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import collab.crdt.SnapshotCodec;
import collab.crdt.SnapshotFormatException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/** A user who edits what they see, numbers their operations, and follows the log. */
final class Typist {

    Replica replica;
    private final Random random;
    private long clientSeq;
    private long cursor;

    Typist(long seed) {
        this.random = new Random(seed);
        this.replica = new Replica(new ReplicaId(new UUID(random.nextLong(), random.nextLong())));
    }

    ClientOperation type(String text) {
        return number(replica.insertLocal(replica.length(), text));
    }

    List<ClientOperation> editAtRandom(int count) {
        List<ClientOperation> operations = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            boolean delete = replica.length() > 0 && random.nextInt(4) == 0;
            operations.add(number(delete
                    ? replica.deleteLocal(random.nextInt(replica.length()), 1)
                    : replica.insertLocal(random.nextInt(replica.length() + 1), "ab")));
        }
        return operations;
    }

    /** Starts again from the newest snapshot if the log no longer reaches back to the cursor. */
    void catchUp(OperationLog log, UUID documentId) {
        while (true) {
            List<LoggedOperation> page;
            try {
                page = log.readAfter(documentId, cursor, 100);
            } catch (LogTruncatedException e) {
                restore(new DocumentLoader(log).newestReadableSnapshot(documentId));
                continue;
            }
            if (page.isEmpty()) {
                return;
            }
            for (LoggedOperation logged : page) {
                replica.receive(logged.operation().operation());
                cursor = logged.serverSeq();
            }
        }
    }

    /** Safe because a typist's own operations are always stored before it reads again. */
    private void restore(Snapshot snapshot) {
        try {
            replica = SnapshotCodec.decode(snapshot.state(), replica.id());
        } catch (SnapshotFormatException e) {
            throw new AssertionError(e);
        }
        cursor = snapshot.upToSeq();
    }

    private ClientOperation number(Operation operation) {
        return new ClientOperation(replica.id(), ++clientSeq, operation);
    }
}
