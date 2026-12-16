package collab.server.log;

/** The stored log breaks one of its own rules. Retrying cannot help; someone has to look. */
public final class CorruptLogException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    CorruptLogException(String message) {
        super(message);
    }

    CorruptLogException(String message, Throwable cause) {
        super(message, cause);
    }
}
