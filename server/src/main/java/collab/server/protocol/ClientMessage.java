package collab.server.protocol;

import collab.crdt.ElementId;
import collab.crdt.ReplicaId;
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

    /**
     * Where the sender's selection is. Each end is named by the character to its left, or is null
     * at the start of the document, so that it stays in place while others type.
     *
     * @param replica the sender's current replica, whose edits also move this selection
     */
    record Presence(String name, ReplicaId replica, ElementId anchor, ElementId head)
            implements ClientMessage {
    }
}
