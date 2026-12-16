package collab.server.log;

import collab.crdt.OperationCodec;
import collab.crdt.OperationFormatException;
import collab.crdt.ReplicaId;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
     * Stores the operations that are new and next in line for their replica, all or none.
     *
     * <p>If this throws, the outcome is unknown: the commit may have succeeded just before the
     * connection was lost. Submitting the same operations again is always safe.
     */
    public AppendResult append(UUID documentId, List<ClientOperation> batch) {
        return transaction.execute(status -> {
            // Held until commit. The next writer then reads this one's head and progress, so
            // numbers are assigned in commit order and duplicates cannot race each other.
            long head = lockHead(documentId);
            Map<ReplicaId, Long> progress = readProgress(documentId, batch);
            List<LoggedOperation> accepted = new ArrayList<>();
            for (ClientOperation operation : batch) {
                if (operation.clientSeq() == progress.get(operation.replica()) + 1) {
                    accepted.add(new LoggedOperation(head + accepted.size() + 1, operation));
                    progress.put(operation.replica(), operation.clientSeq());
                }
            }
            if (!accepted.isEmpty()) {
                write(documentId, accepted, progress);
            }
            return new AppendResult(accepted, progress);
        });
    }

    private long lockHead(UUID documentId) {
        return jdbc.queryForList(
                        "SELECT head_seq FROM documents WHERE id = ? FOR UPDATE", Long.class, documentId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    private Map<ReplicaId, Long> readProgress(UUID documentId, List<ClientOperation> batch) {
        Map<ReplicaId, Long> progress = new HashMap<>();
        batch.forEach(operation -> progress.put(operation.replica(), 0L));
        UUID[] replicas = progress.keySet().stream().map(ReplicaId::value).toArray(UUID[]::new);
        jdbc.query("""
                SELECT replica_id, last_client_seq FROM replica_progress
                WHERE doc_id = ? AND replica_id = ANY (?)
                """,
                row -> {
                    progress.put(readReplica(row), row.getLong("last_client_seq"));
                },
                documentId, replicas);
        return progress;
    }

    private void write(
            UUID documentId, List<LoggedOperation> accepted, Map<ReplicaId, Long> progress) {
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
                INSERT INTO replica_progress (doc_id, replica_id, last_client_seq) VALUES (?, ?, ?)
                ON CONFLICT (doc_id, replica_id)
                DO UPDATE SET last_client_seq = excluded.last_client_seq
                """,
                advanced, advanced.size(), (statement, replica) -> {
                    statement.setObject(1, documentId);
                    statement.setObject(2, replica.value());
                    statement.setLong(3, progress.get(replica));
                });
        jdbc.update("UPDATE documents SET head_seq = ? WHERE id = ?",
                accepted.get(accepted.size() - 1).serverSeq(), documentId);
    }

    /** At most {@code limit} operations after {@code cursor}, in order. Takes no locks. */
    public List<LoggedOperation> readAfter(UUID documentId, long cursor, int limit) {
        List<LoggedOperation> operations = jdbc.query("""
                SELECT server_seq, replica_id, client_seq, payload FROM operations
                WHERE doc_id = ? AND server_seq > ?
                ORDER BY server_seq LIMIT ?
                """,
                (row, index) -> readOperation(documentId, row), documentId, cursor, limit);
        for (int i = 0; i < operations.size(); i++) {
            if (operations.get(i).serverSeq() != cursor + 1 + i) {
                throw new CorruptLogException("document " + documentId + " has no operation "
                        + (cursor + 1 + i));
            }
        }
        return operations;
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
