package collab.server.web;

import collab.server.CollabProperties;
import collab.server.auth.AccessTokens;
import collab.server.log.Compactor;
import collab.server.log.OperationLog;
import collab.server.redis.RedisFanout;
import collab.server.session.DocumentSessions;
import collab.server.session.Fanout;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

@Configuration
@EnableWebSocket
class WebSocketConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(WebSocketConfiguration.class);
    private static final int COMPACTIONS_PER_ROUND = 20;

    /** Tomcat reserves this much for every connection, so larger pastes are split by the client. */
    private static final int MAX_MESSAGE_CHARS = 64 * 1024;

    /**
     * We use no binary messages, but Tomcat also decodes text through this buffer. If a character's
     * bytes do not fit, it waits forever without an error.
     */
    private static final int DECODING_BUFFER_BYTES = 8 * 1024;

    @Bean
    OperationLog operationLog(DataSource dataSource) {
        return new OperationLog(dataSource);
    }

    @Bean
    AccessTokens accessTokens(CollabProperties properties) {
        return new AccessTokens(
                properties.tokenSecret(), properties.tokenLifetime(), Clock.systemUTC());
    }

    /** Session tasks block on the database, so more threads than connections would only wait. */
    @Bean
    ExecutorService sessionPool(@Value("${spring.datasource.hikari.maximum-pool-size}") int size) {
        return Executors.newFixedThreadPool(size, named("session-"));
    }

    /** Unbounded, because each client that reads slowly may block one thread for a few seconds. */
    @Bean
    ExecutorService connectionPool() {
        return Executors.newCachedThreadPool(named("connection-"));
    }

    @Bean
    ScheduledExecutorService timer() {
        return Executors.newSingleThreadScheduledExecutor(named("timer-"));
    }

    /** Accepts no WebSocket extension a client asks for, which turns compression off. */
    private static final class WithoutExtensions extends DefaultHandshakeHandler {
        @Override
        protected List<WebSocketExtension> filterRequestedExtensions(
                ServerHttpRequest request,
                List<WebSocketExtension> requested,
                List<WebSocketExtension> supported) {
            return List.of();
        }
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger number = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + number.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Separate, because polling waits for the database and must not delay {@link #timer}. */
    @Bean
    ScheduledExecutorService fanoutTimer() {
        return Executors.newSingleThreadScheduledExecutor(named("fanout-"));
    }

    @Bean
    Compactor compactor(OperationLog log, CollabProperties properties) {
        return new Compactor(log, properties.snapshotEvery(), properties.retainedOperations());
    }

    /** Compaction can take a while, so it has a thread of its own. */
    @Bean
    ScheduledExecutorService compactionTimer(Compactor compactor, CollabProperties properties) {
        ScheduledExecutorService timer =
                Executors.newSingleThreadScheduledExecutor(named("compaction-"));
        long interval = properties.compactionInterval().toMillis();
        timer.scheduleWithFixedDelay(() -> {
            try {
                compactor.compactDue(COMPACTIONS_PER_ROUND);
            } catch (RuntimeException e) {
                LOG.warn("Could not look for documents to compact", e);
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
        return timer;
    }

    @Bean
    Fanout fanout(CollabProperties properties, ScheduledExecutorService fanoutTimer) {
        return properties.redisUrl().isBlank()
                ? Fanout.NONE
                : new RedisFanout(properties.redisUrl(), fanoutTimer);
    }

    @Bean
    DocumentSessions documentSessions(
            OperationLog log,
            Fanout fanout,
            ExecutorService sessionPool,
            ScheduledExecutorService fanoutTimer,
            CollabProperties properties) {
        DocumentSessions sessions = new DocumentSessions(log, fanout, sessionPool);
        if (fanout instanceof RedisFanout redis) {
            redis.start(new RedisFanout.Receiver() {
                @Override
                public void heard(UUID documentId, long to, String message) {
                    sessions.heard(documentId, to, message);
                }

                @Override
                public void heardPresence(UUID documentId, String session, String message) {
                    sessions.heardPresence(documentId, session, message);
                }
            });
        }
        long interval = properties.headPollInterval().toMillis();
        fanoutTimer.scheduleWithFixedDelay(() -> {
            try {
                sessions.pollHeads();
            } catch (RuntimeException e) {
                // A scheduled task that throws is never run again.
                LOG.warn("Could not compare open documents with the log", e);
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
        return sessions;
    }

    @Bean
    ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(MAX_MESSAGE_CHARS);
        container.setMaxBinaryMessageBufferSize(DECODING_BUFFER_BYTES);
        return container;
    }

    @Bean
    WebSocketConfigurer webSocketRoutes(
            DocumentSessions sessions,
            AccessTokens tokens,
            CollabProperties properties,
            ExecutorService connectionPool,
            ScheduledExecutorService timer) {
        return registry -> registry
                .addHandler(new CollabWebSocketHandler(
                        sessions, tokens, properties, connectionPool, timer), "/ws")
                .setHandshakeHandler(properties.compression()
                        ? new DefaultHandshakeHandler()
                        : new WithoutExtensions())
                .setAllowedOrigins(properties.allowedOrigins().toArray(String[]::new));
    }
}
