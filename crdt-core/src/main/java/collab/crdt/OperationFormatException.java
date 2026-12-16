package collab.crdt;

/** The bytes are not a readable operation. Checked, so that callers must decide what to do. */
public final class OperationFormatException extends Exception {

    private static final long serialVersionUID = 1L;

    OperationFormatException(Throwable cause) {
        super("malformed operation: " + cause.getMessage(), cause);
    }
}
