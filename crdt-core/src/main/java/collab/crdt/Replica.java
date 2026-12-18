package collab.crdt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * One copy of a document. It creates operations for local edits and accepts remote operations in
 * any order, holding each one until the characters it refers to have arrived.
 *
 * <p>Positions and lengths count visible Unicode code points. Not thread-safe: each document is
 * confined to one thread at a time by its owner.
 */
public final class Replica {

    public enum ReceiveResult {
        /** The state changed. */
        APPLIED,
        /** Every effect was already present, or the operation is already waiting. */
        DUPLICATE,
        /** Held until a missing character arrives. */
        BUFFERED,
        /** Dropped. The caller must resynchronise, because this operation is now lost here. */
        BUFFER_FULL
    }

    public static final int DEFAULT_MAX_PENDING = 10_000;

    private final ReplicaId id;
    private final int maxPending;
    private final RgaList list;
    private final Map<ElementId, Set<Operation>> waitingFor = new HashMap<>();
    private int pendingCount;

    public Replica(ReplicaId id) {
        this(id, DEFAULT_MAX_PENDING);
    }

    public Replica(ReplicaId id, int maxPending) {
        this(id, maxPending, new RgaList());
    }

    private Replica(ReplicaId id, int maxPending, RgaList list) {
        this.id = Objects.requireNonNull(id, "id");
        if (maxPending < 0) {
            throw new IllegalArgumentException("maxPending must not be negative: " + maxPending);
        }
        this.maxPending = maxPending;
        this.list = list;
    }

    /** {@code elements} must be in document order and include deleted ones. */
    static Replica restore(ReplicaId id, List<Element> elements) {
        return new Replica(id, DEFAULT_MAX_PENDING, RgaList.restore(elements));
    }

    /** Applies the edit here immediately and returns the operation to send to other replicas. */
    public Insert insertLocal(int position, String text) {
        Objects.checkIndex(position, length() + 1);
        Insert insert = new Insert(
                new ElementId(list.maxCounter() + 1, id), list.originAt(position), text);
        list.apply(insert);
        return insert;
    }

    /** Applies the edit here immediately and returns the operation to send to other replicas. */
    public Delete deleteLocal(int position, int count) {
        Objects.checkFromIndexSize(position, count, length());
        Delete delete = new Delete(toRanges(list.visibleIds(position, count)));
        list.apply(delete);
        return delete;
    }

    /**
     * Why a correct author could not have created this new operation, given that they had seen
     * nothing beyond this state; empty if it is acceptable. A server must ask this before it stores
     * an operation, because one bad entry in a permanent log would break every replica that reads it.
     */
    public Optional<String> problemWith(Operation operation) {
        Optional<ElementId> missing = list.firstMissing(operation);
        if (missing.isPresent()) {
            return Optional.of("refers to unknown character " + missing.get());
        }
        if (operation instanceof Insert insert) {
            if (insert.start().counter() > list.maxCounter() + 1) {
                return Optional.of("counter " + insert.start().counter() + " skips ahead");
            }
            for (int i = 0; i < insert.length(); i++) {
                if (list.contains(insert.start().plus(i))) {
                    return Optional.of("reuses ID " + insert.start().plus(i));
                }
            }
        }
        return Optional.empty();
    }

    public ReceiveResult receive(Operation operation) {
        Optional<ElementId> missing = list.firstMissing(operation);
        if (missing.isPresent()) {
            return hold(operation, missing.get());
        }
        boolean changed = list.apply(operation);
        if (changed) {
            releaseWaiters(operation);
        }
        return changed ? ReceiveResult.APPLIED : ReceiveResult.DUPLICATE;
    }

    private ReceiveResult hold(Operation operation, ElementId missing) {
        Set<Operation> waiters = waitingFor.get(missing);
        if (waiters != null && waiters.contains(operation)) {
            return ReceiveResult.DUPLICATE;
        }
        if (pendingCount >= maxPending) {
            return ReceiveResult.BUFFER_FULL;
        }
        park(operation, missing);
        return ReceiveResult.BUFFERED;
    }

    private void park(Operation operation, ElementId missing) {
        if (waitingFor.computeIfAbsent(missing, key -> new LinkedHashSet<>()).add(operation)) {
            pendingCount++;
        }
    }

    /** Uses an explicit queue because a long chain of dependants would overflow the call stack. */
    private void releaseWaiters(Operation applied) {
        Deque<Operation> queue = new ArrayDeque<>();
        queue.add(applied);
        while (!queue.isEmpty() && pendingCount > 0) {
            if (!(queue.remove() instanceof Insert insert)) {
                continue;
            }
            for (int i = 0; i < insert.length(); i++) {
                Set<Operation> ready = waitingFor.remove(insert.start().plus(i));
                if (ready == null) {
                    continue;
                }
                pendingCount -= ready.size();
                for (Operation operation : ready) {
                    Optional<ElementId> stillMissing = list.firstMissing(operation);
                    if (stillMissing.isPresent()) {
                        park(operation, stillMissing.get());
                    } else if (list.apply(operation)) {
                        queue.add(operation);
                    }
                }
            }
        }
    }

    private static List<IdRange> toRanges(List<ElementId> ids) {
        List<IdRange> ranges = new ArrayList<>();
        int from = 0;
        for (int i = 1; i <= ids.size(); i++) {
            if (i == ids.size() || !ids.get(i).follows(ids.get(i - 1))) {
                ranges.add(new IdRange(ids.get(from), i - from));
                from = i;
            }
        }
        return ranges;
    }

    public ReplicaId id() {
        return id;
    }

    /** Number of visible code points. */
    public int length() {
        return list.visibleLength();
    }

    public String text() {
        return list.text();
    }

    /** Every element in document order, deleted ones included. Two replicas agree if these are equal. */
    public List<Element> elements() {
        return list.elements();
    }

    public int pendingCount() {
        return pendingCount;
    }
}
