package collab.server.log;

import collab.crdt.Replica;
import collab.crdt.Replica.ReceiveResult;
import collab.crdt.ReplicaId;
import collab.crdt.SnapshotCodec;
import collab.crdt.SnapshotFormatException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Rebuilds a document's state from its newest usable snapshot and the log after it. */
public final class DocumentLoader {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentLoader.class);
    private static final int PAGE_SIZE = 1_000;
    /** Each attempt fails only if two compactions finish while it reads. */
    private static final int ATTEMPTS = 3;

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
        for (int attempt = 1; ; attempt++) {
            try {
                return loadOnce(documentId, replicaId);
            } catch (LogTruncatedException e) {
                if (attempt == ATTEMPTS) {
                    throw new CorruptLogException("document " + documentId
                            + " has no usable snapshot for the start of its log", e);
                }
            }
        }
    }

    private LoadedDocument loadOnce(UUID documentId, ReplicaId replicaId) {
        long head = log.headSeq(documentId);
        for (Snapshot snapshot : log.snapshots(documentId)) {
            Replica replica;
            try {
                replica = SnapshotCodec.decode(snapshot.state(), replicaId);
            } catch (SnapshotFormatException e) {
                // The previous snapshot still covers every deleted operation.
                LOG.error("Snapshot {} of document {} is damaged; trying an older one",
                        snapshot.upToSeq(), documentId, e);
                continue;
            }
            return replay(documentId, replica, snapshot.upToSeq(), head);
        }
        return replay(documentId, new Replica(replicaId), 0, head);
    }

    /** Checking costs a decode, but sending a damaged snapshot would stop the client. */
    public Snapshot newestReadableSnapshot(UUID documentId) {
        for (Snapshot snapshot : log.snapshots(documentId)) {
            try {
                SnapshotCodec.decode(snapshot.state(), ReplicaId.random());
                return snapshot;
            } catch (SnapshotFormatException e) {
                LOG.error("Snapshot {} of document {} is damaged", snapshot.upToSeq(), documentId, e);
            }
        }
        throw new CorruptLogException("document " + documentId + " has no readable snapshot");
    }

    private LoadedDocument replay(UUID documentId, Replica replica, long from, long head) {
        long seq = from;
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
