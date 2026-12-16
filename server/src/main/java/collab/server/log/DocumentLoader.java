package collab.server.log;

import collab.crdt.Replica;
import collab.crdt.Replica.ReceiveResult;
import collab.crdt.ReplicaId;
import java.util.List;
import java.util.UUID;

/** Rebuilds a document's state from its log, for example after a restart. */
public final class DocumentLoader {

    private static final int PAGE_SIZE = 1_000;

    /** The state after exactly the first {@code seq} operations of the log. */
    public record LoadedDocument(Replica replica, long seq) {
    }

    private final OperationLog log;

    public DocumentLoader(OperationLog log) {
        this.log = log;
    }

    /**
     * Needs no transaction: committed operations never change and appear in order, so pages read at
     * different moments still join up into one prefix of the log.
     */
    public LoadedDocument load(UUID documentId, ReplicaId replicaId) {
        long head = log.headSeq(documentId);
        Replica replica = new Replica(replicaId);
        long seq = 0;
        List<LoggedOperation> page;
        do {
            page = log.readAfter(documentId, seq, PAGE_SIZE);
            for (LoggedOperation logged : page) {
                ReceiveResult result = replica.receive(logged.operation().operation());
                if (result == ReceiveResult.BUFFERED) {
                    throw new CorruptLogException("document " + documentId + " operation "
                            + logged.serverSeq() + " refers to a character that is not before it");
                }
                seq = logged.serverSeq();
            }
        } while (page.size() == PAGE_SIZE);
        if (seq < head) {
            throw new CorruptLogException(
                    "document " + documentId + " ends at " + seq + " but its head is " + head);
        }
        return new LoadedDocument(replica, seq);
    }
}
