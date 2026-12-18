package collab.server.log;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A real PostgreSQL. Testcontainers turns fsync off by default, which would fake durability. */
public final class TestDatabase {

    private static final PostgreSQLContainer SHARED = start();

    private TestDatabase() {
    }

    static final OperationLog.Admission ADMIT_ALL = new OperationLog.Admission() {
        @Override
        public void lockedAt(long head) {
        }

        @Override
        public Optional<String> problemWith(ClientOperation operation) {
            return Optional.empty();
        }
    };

    static AppendResult append(OperationLog log, UUID documentId, List<ClientOperation> operations) {
        return log.append(documentId,
                operations.stream()
                        .map(operation -> new OperationLog.Submitted("tester", operation))
                        .toList(),
                ADMIT_ALL);
    }

    public static PostgreSQLContainer shared() {
        return SHARED;
    }

    public static PostgreSQLContainer start() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:18.7-alpine")
                .withCommand("postgres", "-c", "fsync=on");
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .load()
                .migrate();
        return container;
    }

    /** Each call opens its own pool, as a separate application instance would. */
    public static HikariDataSource connect() {
        return connect(SHARED, SHARED.getJdbcUrl());
    }

    public static HikariDataSource connect(PostgreSQLContainer container, String url) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(container.getUsername());
        config.setPassword(container.getPassword());
        config.setMaximumPoolSize(8);
        return new HikariDataSource(config);
    }

    /**
     * While {@code armed}, every commit reports a lost connection.
     *
     * @param commits whether the commit took effect before the connection was lost
     */
    public static DataSource failingCommits(
            DataSource target, BooleanSupplier armed, boolean commits) {
        return new DelegatingDataSource(target) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                return (Connection) Proxy.newProxyInstance(
                        Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("commit") && armed.getAsBoolean()) {
                                if (commits) {
                                    real.commit();
                                } else {
                                    real.rollback();
                                }
                                throw new SQLException("connection lost", "08006");
                            }
                            try {
                                return method.invoke(real, arguments);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }

    /** While {@code armed}, no connection can be opened, as if the database were down. */
    public static DataSource failingReads(DataSource target, BooleanSupplier armed) {
        return new DelegatingDataSource(target) {
            @Override
            public Connection getConnection() throws SQLException {
                if (armed.getAsBoolean()) {
                    throw new SQLException("database unreachable", "08001");
                }
                return super.getConnection();
            }
        };
    }
}
