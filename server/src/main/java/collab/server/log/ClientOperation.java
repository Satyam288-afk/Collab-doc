package collab.server.log;

import collab.crdt.Insert;
import collab.crdt.Operation;
import collab.crdt.ReplicaId;
import java.util.Objects;

/** An operation as its author numbered it: 1, 2, 3 and so on for each replica, without gaps. */
public record ClientOperation(ReplicaId replica, long clientSeq, Operation operation) {

    public ClientOperation {
        Objects.requireNonNull(replica, "replica");
        Objects.requireNonNull(operation, "operation");
        if (clientSeq < 1) {
            throw new IllegalArgumentException("clientSeq must be positive: " + clientSeq);
        }
        if (operation instanceof Insert insert && !insert.start().replica().equals(replica)) {
            throw new IllegalArgumentException("insert was not created by " + replica);
        }
    }
}
