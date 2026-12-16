package collab.crdt;

/** The bytes are not a readable snapshot. Checked, so that callers must plan a fallback. */
public final class SnapshotFormatException extends Exception {

    private static final long serialVersionUID = 1L;

    SnapshotFormatException(String message) {
        super(message);
    }

    SnapshotFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
