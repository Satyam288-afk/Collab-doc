package collab.crdt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes the correct document directly from its definition: walk the tree of origins depth first,
 * visiting siblings in descending ID order. It shares no algorithm with {@link RgaList}, and it
 * compares replica IDs as text, the way the browser will, not through {@link ReplicaId#compareTo}.
 */
final class ReferenceRga {

    private static final Comparator<Element> ASCENDING =
            Comparator.comparingLong((Element element) -> element.id().counter())
                    .thenComparing(element -> element.id().replica().toString());

    private ReferenceRga() {
    }

    static List<Element> documentOf(Collection<? extends Operation> operations) {
        Set<ElementId> deleted = new HashSet<>();
        for (Operation operation : operations) {
            if (operation instanceof Delete delete) {
                deleted.addAll(targetsOf(delete));
            }
        }
        Map<ElementId, List<Element>> children = new HashMap<>();
        for (Operation operation : new LinkedHashSet<>(operations)) {
            if (operation instanceof Insert insert) {
                ElementId parent = insert.origin();
                int[] codePoints = insert.text().codePoints().toArray();
                for (int i = 0; i < codePoints.length; i++) {
                    ElementId id = insert.start().plus(i);
                    boolean gone = deleted.contains(id);
                    children.computeIfAbsent(parent, key -> new ArrayList<>())
                            .add(new Element(id, gone ? 0 : codePoints[i], gone));
                    parent = id;
                }
            }
        }
        children.values().forEach(siblings -> siblings.sort(ASCENDING));

        List<Element> document = new ArrayList<>();
        Deque<Element> stack = new ArrayDeque<>();
        children.getOrDefault(ElementId.ROOT, List.of()).forEach(stack::push);
        while (!stack.isEmpty()) {
            Element element = stack.pop();
            document.add(element);
            children.getOrDefault(element.id(), List.of()).forEach(stack::push);
        }
        return document;
    }

    /** The delivered operations whose dependencies, direct and indirect, were all delivered too. */
    static Set<Operation> applicable(Collection<? extends Operation> delivered) {
        Set<Operation> ready = new LinkedHashSet<>();
        Set<ElementId> present = new HashSet<>(Set.of(ElementId.ROOT));
        boolean progress = true;
        while (progress) {
            progress = false;
            for (Operation operation : delivered) {
                if (!ready.contains(operation) && present.containsAll(dependenciesOf(operation))) {
                    ready.add(operation);
                    present.addAll(createdBy(operation));
                    progress = true;
                }
            }
        }
        return ready;
    }

    static List<ElementId> createdBy(Operation operation) {
        return operation instanceof Insert insert
                ? expand(insert.start(), (int) insert.text().codePoints().count())
                : List.of();
    }

    static List<ElementId> targetsOf(Delete delete) {
        List<ElementId> ids = new ArrayList<>();
        delete.targets().forEach(range -> ids.addAll(expand(range.start(), range.length())));
        return ids;
    }

    private static List<ElementId> dependenciesOf(Operation operation) {
        return operation instanceof Insert insert
                ? List.of(insert.origin())
                : targetsOf((Delete) operation);
    }

    private static List<ElementId> expand(ElementId start, int length) {
        List<ElementId> ids = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            ids.add(start.plus(i));
        }
        return ids;
    }
}
