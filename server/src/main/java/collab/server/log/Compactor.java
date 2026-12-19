package collab.server.log;

import collab.crdt.Replica;
import collab.crdt.ReplicaId;
import collab.crdt.SnapshotCodec;
import collab.crdt.SnapshotFormatException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Replaces the start of a document's log with a snapshot. Two snapshots are kept, and only
 * operations that the older one covers are deleted, so a damaged newest snapshot can be rebuilt.
 *
 * <p>Instances do not coordinate. If two compact the same document at once, they build the same
 * snapshot, and storing and truncating are both safe to repeat.
 */
public final class Compactor {

    private static final Logger LOG = LoggerFactory.getLogger(Compactor.class);

    private final OperationLog log;
    private final long snapshotEvery;
    private final long retained;

    /**
     * @param snapshotEvery how many operations must follow the newest snapshot before the next
     * @param retained how many recent operations always stay, so that a client that was briefly
     *     away receives operations and not the whole document
     */
    public Compactor(OperationLog log, long snapshotEvery, long retained) {
        this.log = log;
        this.snapshotEvery = snapshotEvery;
        this.retained = retained;
    }

    /** Compacts up to {@code limit} documents that are due. */
    public void compactDue(int limit) {
        for (UUID documentId : log.needingSnapshots(snapshotEvery, limit)) {
            try {
                compact(documentId);
            } catch (RuntimeException e) {
                LOG.error("Could not compact document {}", documentId, e);
            }
        }
    }

    /** Returns whether a snapshot was stored. */
    public boolean compact(UUID documentId) {
        List<Snapshot> existing = log.snapshots(documentId);
        long previous = existing.isEmpty() ? 0 : existing.get(0).upToSeq();
        // Built from the log, not from a session's memory, so recovery is exercised all the time.
        DocumentLoader.LoadedDocument loaded =
                new DocumentLoader(log).load(documentId, ReplicaId.random());
        if (loaded.seq() - previous < snapshotEvery) {
            return false;
        }
        byte[] state = SnapshotCodec.encode(loaded.replica());
        verify(documentId, state, loaded.replica());
        log.saveSnapshot(documentId, new Snapshot(loaded.seq(), state));
        if (previous > 0) {
            long floor = Math.min(previous, loaded.seq() - retained);
            if (floor > 0) {
                log.truncate(documentId, floor, previous);
            }
        }
        return true;
    }

    /** Deleting operations depends on this snapshot, so it must read back exactly. */
    private static void verify(UUID documentId, byte[] state, Replica replica) {
        try {
            if (!SnapshotCodec.decode(state, replica.id()).elements().equals(replica.elements())) {
                throw new IllegalStateException("snapshot of " + documentId + " reads back differently");
            }
        } catch (SnapshotFormatException e) {
            throw new IllegalStateException("snapshot of " + documentId + " cannot be read back", e);
        }
    }
}
