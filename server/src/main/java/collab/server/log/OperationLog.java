package collab.server.log;

import collab.crdt.OperationCodec;
import collab.crdt.OperationFormatException;
import collab.crdt.ReplicaId;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The durable, ordered history of every document, and the source of truth for the whole system.
 *
 * <p>Within a document, sequence numbers start at 1, have no gaps, and become visible in order. A
 * reader that has seen N can therefore ask for everything after N and never miss an operation.
 */
public final class OperationLog {

    /** An operation and the authenticated user who sent it. */
    public record Submitted(String userId, ClientOperation operation) {
    }

    /** The document's own rules, applied while the document is locked. */
    public interface Admission {

        /** Called once, first. Operations up to {@code head} are committed and can be read. */
        void lockedAt(long head);

        /** Why a new operation must not be stored. If empty, it becomes part of the document. */
        Optional<String> problemWith(ClientOperation operation);
    }

    private record Progress(String userId, long clientSeq) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public OperationLog(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
    }

    public void createDocument(UUID documentId, String title) {
        jdbc.update("INSERT INTO documents (id, title) VALUES (?, ?)", documentId, title);
    }

    /**
     * Stores the operations that are new, next in line for their replica, owned by the submitting
     * user and admitted by {@code admission}. Those are stored all together or not at all.
     *
     * <p>If this throws, the outcome is unknown: the commit may have succeeded just before the
     * connection was lost. Submitting the same operations again is always safe.
     */
    public AppendResult append(UUID documentId, List<Submitted> batch, Admission admission) {
        return transaction.execute(status -> {
            // Held until commit. The next writer then reads this one's head and progress, so
            // numbers are assigned in commit order and duplicates cannot race each other.
            long head = lockHead(documentId);
            Map<ReplicaId, Progress> progress = readProgress(documentId, batch);
            admission.lockedAt(head);
            List<LoggedOperation> accepted = new ArrayList<>();
            Map<ReplicaId, String> refused = new HashMap<>();
            for (Submitted submitted : batch) {
                ClientOperation operation = submitted.operation();
                ReplicaId replica = operation.replica();
                Progress current = progress.computeIfAbsent(
                        replica, key -> new Progress(submitted.userId(), 0));
                if (!current.userId().equals(submitted.userId())) {
                    refused.put(replica, "replica belongs to another user");
                } else if (operation.clientSeq() == current.clientSeq() + 1) {
                    Optional<String> problem = admission.problemWith(operation);
                    if (problem.isPresent()) {
                        refused.put(replica, problem.get());
                    } else {
                        accepted.add(new LoggedOperation(head + accepted.size() + 1, operation));
                        progress.put(replica, new Progress(current.userId(), operation.clientSeq()));
                    }
                }
            }
            if (!accepted.isEmpty()) {
                write(documentId, accepted, progress);
            }
            Map<ReplicaId, Long> lastSeqs = new HashMap<>();
            progress.forEach((replica, value) -> lastSeqs.put(replica, value.clientSeq()));
            return new AppendResult(accepted, lastSeqs, refused);
        });
    }

    private long lockHead(UUID documentId) {
        return jdbc.queryForList(
                        "SELECT head_seq FROM documents WHERE id = ? FOR UPDATE", Long.class, documentId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    private Map<ReplicaId, Progress> readProgress(UUID documentId, List<Submitted> batch) {
        Map<ReplicaId, Progress> progress = new HashMap<>();
        UUID[] replicas = batch.stream()
                .map(submitted -> submitted.operation().replica().value())
                .distinct()
                .toArray(UUID[]::new);
        jdbc.query("""
                SELECT replica_id, user_id, last_client_seq FROM replica_progress
                WHERE doc_id = ? AND replica_id = ANY (?)
                """,
                row -> {
                    progress.put(readReplica(row), new Progress(
                            row.getString("user_id"), row.getLong("last_client_seq")));
                },
                documentId, replicas);
        return progress;
    }

    private void write(
            UUID documentId, List<LoggedOperation> accepted, Map<ReplicaId, Progress> progress) {
        jdbc.batchUpdate("""
                INSERT INTO operations (doc_id, server_seq, replica_id, client_seq, payload)
                VALUES (?, ?, ?, ?, ?)
                """,
                accepted, accepted.size(), (statement, logged) -> {
                    ClientOperation operation = logged.operation();
                    statement.setObject(1, documentId);
                    statement.setLong(2, logged.serverSeq());
                    statement.setObject(3, operation.replica().value());
                    statement.setLong(4, operation.clientSeq());
                    statement.setBytes(5,
                            OperationCodec.encode(operation.operation(), operation.replica()));
                });
        List<ReplicaId> advanced =
                accepted.stream().map(logged -> logged.operation().replica()).distinct().toList();
        jdbc.batchUpdate("""
                INSERT INTO replica_progress (doc_id, replica_id, user_id, last_client_seq)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (doc_id, replica_id)
                DO UPDATE SET last_client_seq = excluded.last_client_seq
                """,
                advanced, advanced.size(), (statement, replica) -> {
                    statement.setObject(1, documentId);
                    statement.setObject(2, replica.value());
                    statement.setString(3, progress.get(replica).userId());
                    statement.setLong(4, progress.get(replica).clientSeq());
                });
        jdbc.update("UPDATE documents SET head_seq = ? WHERE id = ?",
                accepted.get(accepted.size() - 1).serverSeq(), documentId);
    }

    /**
     * At most {@code limit} operations after {@code cursor}, in order. Takes no locks.
     *
     * @throws LogTruncatedException if operations after {@code cursor} were deleted
     */
    public List<LoggedOperation> readAfter(UUID documentId, long cursor, int limit) {
        List<LoggedOperation> operations = jdbc.query("""
                SELECT server_seq, replica_id, client_seq, payload FROM operations
                WHERE doc_id = ? AND server_seq > ?
                ORDER BY server_seq LIMIT ?
                """,
                (row, index) -> readOperation(documentId, row), documentId, cursor, limit);
        boolean startsRight = !operations.isEmpty() && operations.get(0).serverSeq() == cursor + 1;
        if (!startsRight && cursor < floor(documentId)) {
            throw new LogTruncatedException(
                    "document " + documentId + " has no operations after " + cursor + " any more");
        }
        for (int i = 0; i < operations.size(); i++) {
            if (operations.get(i).serverSeq() != cursor + 1 + i) {
                throw new CorruptLogException("document " + documentId + " has no operation "
                        + (cursor + 1 + i));
            }
        }
        return operations;
    }

    /** Changes only when an operator restores the database, since cursors then stop being valid. */
    public int epoch(UUID documentId) {
        return jdbc.queryForList("SELECT log_epoch FROM documents WHERE id = ?", Integer.class, documentId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    /** Operations up to this number may have been deleted. */
    public long floor(UUID documentId) {
        return jdbc.queryForList("SELECT log_floor FROM documents WHERE id = ?", Long.class, documentId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    /** Snapshots that can replace the start of the log, newest first. */
    public List<Snapshot> snapshots(UUID documentId) {
        return jdbc.query("""
                SELECT up_to_seq, state FROM snapshots WHERE doc_id = ? ORDER BY up_to_seq DESC
                """,
                (row, index) -> new Snapshot(row.getLong("up_to_seq"), row.getBytes("state")),
                documentId);
    }

    /** Stores nothing if a snapshot at this position exists, since it must be the same. */
    public void saveSnapshot(UUID documentId, Snapshot snapshot) {
        jdbc.update("""
                INSERT INTO snapshots (doc_id, up_to_seq, state) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """, documentId, snapshot.upToSeq(), snapshot.state());
    }

    /**
     * Deletes the operations up to {@code floor} and every snapshot older than {@code keepFrom}.
     * The caller must have stored a snapshot at or after {@code floor}, and {@code keepFrom} must
     * not be after it.
     */
    public void truncate(UUID documentId, long floor, long keepFrom) {
        transaction.executeWithoutResult(status -> {
            // Writers take this lock first too, so no append interleaves with the deletion.
            lockHead(documentId);
            jdbc.update("UPDATE documents SET log_floor = greatest(log_floor, ?) WHERE id = ?",
                    floor, documentId);
            jdbc.update("DELETE FROM operations WHERE doc_id = ? AND server_seq <= ?",
                    documentId, floor);
            jdbc.update("DELETE FROM snapshots WHERE doc_id = ? AND up_to_seq < ?",
                    documentId, keepFrom);
        });
    }

    /** Documents whose log has grown by at least {@code operations} since their newest snapshot. */
    public List<UUID> needingSnapshots(long operations, int limit) {
        return jdbc.queryForList("""
                SELECT id FROM documents d
                WHERE head_seq - coalesce(
                    (SELECT max(up_to_seq) FROM snapshots s WHERE s.doc_id = d.id), 0) >= ?
                LIMIT ?
                """, UUID.class, operations, limit);
    }

    /** The current {@link #headSeq} of each document that exists. */
    public Map<UUID, Long> heads(Collection<UUID> documentIds) {
        Map<UUID, Long> heads = new HashMap<>();
        jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, head_seq FROM documents WHERE id = ANY (?)");
            statement.setArray(1, connection.createArrayOf("uuid", documentIds.toArray()));
            return statement;
        }, row -> {
            heads.put(row.getObject("id", UUID.class), row.getLong("head_seq"));
        });
        return heads;
    }

    public String title(UUID documentId) {
        return jdbc.queryForList("SELECT title FROM documents WHERE id = ?", String.class, documentId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    public long headSeq(UUID documentId) {
        return jdbc.queryForList("SELECT head_seq FROM documents WHERE id = ?", Long.class, documentId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    private static LoggedOperation readOperation(UUID documentId, ResultSet row) throws SQLException {
        long serverSeq = row.getLong("server_seq");
        ReplicaId replica = readReplica(row);
        try {
            return new LoggedOperation(serverSeq, new ClientOperation(
                    replica,
                    row.getLong("client_seq"),
                    OperationCodec.decode(row.getBytes("payload"), replica)));
        } catch (OperationFormatException e) {
            throw new CorruptLogException(
                    "document " + documentId + " operation " + serverSeq + " is unreadable", e);
        }
    }

    private static ReplicaId readReplica(ResultSet row) throws SQLException {
        return new ReplicaId(row.getObject("replica_id", UUID.class));
    }
}
