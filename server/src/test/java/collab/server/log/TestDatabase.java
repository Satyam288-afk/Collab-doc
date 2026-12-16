package collab.server.log;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A real PostgreSQL. Testcontainers turns fsync off by default, which would fake durability. */
final class TestDatabase {

    private static final PostgreSQLContainer SHARED = start();

    private TestDatabase() {
    }

    static PostgreSQLContainer start() {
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
    static HikariDataSource connect() {
        return connect(SHARED, SHARED.getJdbcUrl());
    }

    static HikariDataSource connect(PostgreSQLContainer container, String url) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(container.getUsername());
        config.setPassword(container.getPassword());
        config.setMaximumPoolSize(8);
        return new HikariDataSource(config);
    }
}
