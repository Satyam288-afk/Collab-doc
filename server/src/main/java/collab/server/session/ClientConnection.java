package collab.server.session;

/** One connected client, as a document session sees it. */
public interface ClientConnection {

    String userId();

    /** Unique to this connection, across all instances. */
    String id();

    boolean isOpen();

    /** Queues a message without blocking. Closes the connection if too much is already queued. */
    void send(String message);

    /**
     * Delivers a message before returning, however slow the client is. May be called only before
     * the client joins a session, on the connection's own thread.
     */
    void sendAndWait(String message);

    /** Ends the connection without blocking. Messages not yet delivered may be lost. */
    void close(CloseReason reason, String detail);
}
