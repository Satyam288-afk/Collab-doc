package collab.crdt;

import java.util.List;

/** Marks characters as deleted. It names only characters its author could see. */
public record Delete(List<IdRange> targets) implements Operation {

    public Delete {
        targets = List.copyOf(targets);
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("targets must not be empty");
        }
    }
}
