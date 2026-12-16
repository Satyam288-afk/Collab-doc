package collab.server.session;

/** Why the server ends a connection. docs/PROTOCOL.md says how a client must react to each. */
public enum CloseReason {
    /** Something is temporarily wrong here. Reconnect after a delay and resend. */
    TRY_AGAIN(1013),
    /** The client reads too slowly. Reconnect and catch up from the cursor. */
    TOO_SLOW(4408),
    /** A message broke the protocol. Reconnecting will not help. */
    BAD_MESSAGE(4400),
    /** The token is missing, invalid or expired. */
    UNAUTHORIZED(4401),
    /** The cursor means nothing here. Discard server state and start again from cursor 0. */
    RESET(4409),
    /** An operation can never be accepted. Resending it will not help. */
    REFUSED(4422);

    private final int code;

    CloseReason(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }
}
