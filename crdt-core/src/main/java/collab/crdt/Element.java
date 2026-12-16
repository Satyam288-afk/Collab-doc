package collab.crdt;

/** Read-only view of one stored character. A deleted element keeps its ID but not its content. */
public record Element(ElementId id, int codePoint, boolean deleted) {
}
