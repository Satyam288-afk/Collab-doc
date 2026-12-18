package collab.server.log;

import collab.crdt.ReplicaId;
import java.util.List;
import java.util.Map;

/**
 * The outcome of a committed append.
 *
 * @param appended what was added, in log order
 * @param progress the last clientSeq in the log for each replica in the batch. Anything submitted
 *     at or below it is stored and can be acknowledged, including duplicates. Anything above it was
 *     refused because an earlier operation is missing; the client must resend from progress + 1
 * @param refused why a replica's next operation can never be accepted. Resending will not help
 */
public record AppendResult(
        List<LoggedOperation> appended,
        Map<ReplicaId, Long> progress,
        Map<ReplicaId, String> refused) {

    public AppendResult {
        appended = List.copyOf(appended);
        progress = Map.copyOf(progress);
        refused = Map.copyOf(refused);
    }
}
