package collab.server.log;

/** A committed operation and its permanent position in the document's log. */
public record LoggedOperation(long serverSeq, ClientOperation operation) {
}
