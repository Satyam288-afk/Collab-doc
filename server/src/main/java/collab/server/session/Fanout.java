package collab.server.session;

import java.util.UUID;

/**
 * Tells other instances that a document's log has grown. Delivery is not guaranteed: receivers
 * read anything they missed from the log, and they poll it in case the last message was lost.
 */
@FunctionalInterface
public interface Fanout {

    Fanout NONE = (documentId, to, message) -> { };

    /**
     * @param to the last sequence number now stored
     * @param message the operations ending at {@code to}, exactly as sent to clients, or null if
     *     receivers must read them from the log
     */
    void publish(UUID documentId, long to, String message);

    /** Where someone's selection is, or that they left. Never stored, and losing it is harmless. */
    default void publishPresence(UUID documentId, String session, String message) {
    }
}
