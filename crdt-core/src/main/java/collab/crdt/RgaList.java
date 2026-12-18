package collab.crdt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The RGA itself: a linked list of characters, including deleted ones, with an index by ID.
 * Callers must supply an operation's dependencies first; {@link Replica} takes care of that.
 */
final class RgaList {

    private static final class Node {
        final ElementId id;
        int codePoint;
        boolean deleted;
        Node next;

        Node(ElementId id, int codePoint) {
            this.id = id;
            this.codePoint = codePoint;
        }
    }

    private final Node root = new Node(ElementId.ROOT, 0);
    private final Map<ElementId, Node> index = new HashMap<>();
    private long maxCounter;
    private int visibleLength;

    RgaList() {
        index.put(ElementId.ROOT, root);
    }

    /** Links elements in the given order without searching, since a snapshot is already ordered. */
    static RgaList restore(List<Element> elements) {
        RgaList list = new RgaList();
        Node last = list.root;
        for (Element element : elements) {
            Node node = new Node(element.id(), element.codePoint());
            node.deleted = element.deleted();
            if (list.index.putIfAbsent(node.id, node) != null) {
                throw new IllegalArgumentException("ID appears twice: " + node.id);
            }
            last.next = node;
            last = node;
            list.maxCounter = Math.max(list.maxCounter, node.id.counter());
            list.visibleLength += node.deleted ? 0 : 1;
        }
        return list;
    }

    Optional<ElementId> firstMissing(Operation operation) {
        if (operation instanceof Insert insert) {
            return index.containsKey(insert.origin())
                    ? Optional.empty()
                    : Optional.of(insert.origin());
        }
        for (IdRange range : ((Delete) operation).targets()) {
            for (int i = 0; i < range.length(); i++) {
                ElementId id = range.start().plus(i);
                if (!index.containsKey(id)) {
                    return Optional.of(id);
                }
            }
        }
        return Optional.empty();
    }

    boolean contains(ElementId id) {
        return index.containsKey(id);
    }

    /** Returns whether the state changed. */
    boolean apply(Operation operation) {
        return operation instanceof Insert insert
                ? applyInsert(insert)
                : applyDelete((Delete) operation);
    }

    private boolean applyInsert(Insert insert) {
        int[] codePoints = insert.text().codePoints().toArray();
        rejectConflicts(insert.start(), codePoints);

        boolean changed = false;
        Node origin = index.get(insert.origin());
        for (int i = 0; i < codePoints.length; i++) {
            ElementId id = insert.start().plus(i);
            Node node = index.get(id);
            if (node == null) {
                node = new Node(id, codePoints[i]);
                linkAfter(origin, node);
                changed = true;
            }
            origin = node;
        }
        return changed;
    }

    /** Checked for the whole run before anything is linked, so a conflict leaves no partial insert. */
    private void rejectConflicts(ElementId start, int[] codePoints) {
        for (int i = 0; i < codePoints.length; i++) {
            Node existing = index.get(start.plus(i));
            if (existing != null && !existing.deleted && existing.codePoint != codePoints[i]) {
                throw new IdConflictException(existing.id);
            }
        }
    }

    /** Passing every larger ID is what orders concurrent inserts identically on all replicas. */
    private void linkAfter(Node origin, Node node) {
        Node left = origin;
        while (left.next != null && left.next.id.compareTo(node.id) > 0) {
            left = left.next;
        }
        node.next = left.next;
        left.next = node;
        index.put(node.id, node);
        maxCounter = Math.max(maxCounter, node.id.counter());
        visibleLength++;
    }

    private boolean applyDelete(Delete delete) {
        boolean changed = false;
        for (IdRange range : delete.targets()) {
            for (int i = 0; i < range.length(); i++) {
                Node node = index.get(range.start().plus(i));
                if (!node.deleted) {
                    node.deleted = true;
                    node.codePoint = 0;
                    visibleLength--;
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** The ID to insert after so that new text appears at {@code position}. */
    ElementId originAt(int position) {
        return position == 0 ? ElementId.ROOT : visibleIds(position - 1, 1).get(0);
    }

    List<ElementId> visibleIds(int from, int count) {
        List<ElementId> ids = new ArrayList<>(count);
        int position = 0;
        for (Node node = root.next; ids.size() < count; node = node.next) {
            if (!node.deleted && position++ >= from) {
                ids.add(node.id);
            }
        }
        return ids;
    }

    long maxCounter() {
        return maxCounter;
    }

    int visibleLength() {
        return visibleLength;
    }

    String text() {
        StringBuilder text = new StringBuilder(visibleLength);
        for (Node node = root.next; node != null; node = node.next) {
            if (!node.deleted) {
                text.appendCodePoint(node.codePoint);
            }
        }
        return text.toString();
    }

    List<Element> elements() {
        List<Element> elements = new ArrayList<>(index.size() - 1);
        for (Node node = root.next; node != null; node = node.next) {
            elements.add(new Element(node.id, node.codePoint, node.deleted));
        }
        return elements;
    }
}
