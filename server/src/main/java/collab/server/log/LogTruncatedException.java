package collab.server.log;

/**
 * The operations asked for were deleted, because a snapshot now holds their effect. Not an error:
 * the reader must start from the snapshot.
 */
public final class LogTruncatedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public LogTruncatedException(String message) {
        super(message);
    }
}
