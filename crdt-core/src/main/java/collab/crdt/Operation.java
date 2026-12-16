package collab.crdt;

/** An immutable edit. Applying the same operation to any replica, any number of times, is safe. */
public sealed interface Operation permits Insert, Delete {
}
