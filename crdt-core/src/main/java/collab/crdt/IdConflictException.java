package collab.crdt;

/**
 * One ID was used for two different characters, which means two writers shared a ReplicaId.
 * Convergence is no longer guaranteed, so the replica must be discarded and rebuilt from the log.
 */
public final class IdConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    IdConflictException(ElementId id) {
        super("ID already belongs to a different character: " + id);
    }
}
