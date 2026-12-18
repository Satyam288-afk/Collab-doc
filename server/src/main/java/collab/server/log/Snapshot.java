package collab.server.log;

/** The bytes of {@code SnapshotCodec} for a document's first {@code upToSeq} operations. */
public record Snapshot(long upToSeq, byte[] state) {
}
