package collab.server.protocol;

import collab.server.log.ClientOperation;
import java.util.List;

/** What a client may send. The JSON forms are documented in docs/PROTOCOL.md. */
public sealed interface ClientMessage {

    /** @param epoch the epoch that {@code cursor} belongs to; irrelevant while the cursor is 0 */
    record Hello(String token, long cursor, int epoch) implements ClientMessage {
    }

    record Submit(List<ClientOperation> operations) implements ClientMessage {
    }

    record Ping() implements ClientMessage {
    }
}
