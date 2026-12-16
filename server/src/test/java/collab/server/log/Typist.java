package collab.server.log;

import collab.crdt.Operation;
import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/** A user who edits what they see, numbers their operations, and follows the log. */
final class Typist {

    final Replica replica;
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

    void catchUp(OperationLog log, UUID documentId) {
        List<LoggedOperation> page;
        do {
            page = log.readAfter(documentId, cursor, 100);
            for (LoggedOperation logged : page) {
                replica.receive(logged.operation().operation());
                cursor = logged.serverSeq();
            }
        } while (!page.isEmpty());
    }

    private ClientOperation number(Operation operation) {
        return new ClientOperation(replica.id(), ++clientSeq, operation);
    }
}
