package collab.server.redis;

import collab.server.session.Fanout;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ClientOptions.DisconnectedBehavior;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fan-out through Redis Pub/Sub, which delivers at most once. A message lost while Redis or the
 * network is down is never redelivered, which is why receivers also poll the database.
 *
 * <p>All documents share one channel, so an instance never has to subscribe before it reads a
 * document. The price is that every instance receives every document's operations. Past a few
 * instances, a channel per document would be the first thing to change.
 *
 * <p>A message is {@code "<document> <to>\n<operations>"}; the operations may be empty. Presence
 * goes on a second channel as {@code "<document> <session>\n<message>"}.
 */
public final class RedisFanout implements Fanout, AutoCloseable {

    /** Receives what any instance published, this one included. */
    public interface Receiver {
        void heard(UUID documentId, long to, String message);

        void heardPresence(UUID documentId, String session, String message);
    }

    static final String CHANNEL = "collab:operations";
    static final String PRESENCE_CHANNEL = "collab:presence";
    private static final Logger LOG = LoggerFactory.getLogger(RedisFanout.class);
    private static final Duration RETRY = Duration.ofSeconds(2);

    private final RedisClient client;
    private final ScheduledExecutorService timer;
    private volatile StatefulRedisConnection<String, String> publisher;
    private volatile StatefulRedisPubSubConnection<String, String> subscriber;
    private volatile boolean closed;

    public RedisFanout(String url, ScheduledExecutorService timer) {
        this.client = RedisClient.create(url);
        // Without this, commands wait in an unbounded queue while Redis is unreachable.
        client.setOptions(ClientOptions.builder()
                .disconnectedBehavior(DisconnectedBehavior.REJECT_COMMANDS)
                .timeoutOptions(TimeoutOptions.enabled(Duration.ofSeconds(2)))
                .build());
        this.timer = timer;
    }

    /**
     * Connects in the background and keeps trying, so that the server also starts without Redis.
     * Once connected, the client reconnects and subscribes again by itself.
     */
    public void start(Receiver receiver) {
        timer.execute(() -> connect(receiver));
    }

    private void connect(Receiver receiver) {
        if (closed) {
            return;
        }
        try {
            StatefulRedisPubSubConnection<String, String> connection = client.connectPubSub();
            connection.addListener(new RedisPubSubAdapter<>() {
                @Override
                public void message(String channel, String message) {
                    if (channel.equals(CHANNEL)) {
                        receive(message, receiver);
                    } else {
                        receivePresence(message, receiver);
                    }
                }
            });
            connection.sync().subscribe(CHANNEL, PRESENCE_CHANNEL);
            subscriber = connection;
            publisher = client.connect();
            LOG.info("Connected to Redis");
        } catch (RedisException e) {
            LOG.warn("Redis is unreachable; trying again in {}", RETRY, e);
            if (subscriber != null) {
                subscriber.close();
                subscriber = null;
            }
            timer.schedule(() -> connect(receiver), RETRY.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    /** Whether this instance both publishes and is subscribed. Until then, messages can be missed. */
    public boolean isConnected() {
        return publisher != null && subscriber != null;
    }

    private static void receive(String message, Receiver receiver) {
        try {
            int lineEnd = message.indexOf('\n');
            String[] header = message.substring(0, lineEnd).split(" ");
            String operations = message.substring(lineEnd + 1);
            receiver.heard(UUID.fromString(header[0]), Long.parseLong(header[1]),
                    operations.isEmpty() ? null : operations);
        } catch (RuntimeException e) {
            LOG.warn("Ignoring a malformed fan-out message", e);
        }
    }

    private static void receivePresence(String message, Receiver receiver) {
        try {
            int lineEnd = message.indexOf('\n');
            String[] header = message.substring(0, lineEnd).split(" ");
            receiver.heardPresence(UUID.fromString(header[0]), header[1], message.substring(lineEnd + 1));
        } catch (RuntimeException e) {
            LOG.warn("Ignoring a malformed presence message", e);
        }
    }

    @Override
    public void publishPresence(UUID documentId, String session, String message) {
        send(PRESENCE_CHANNEL, documentId + " " + session + "\n" + message);
    }

    /** Never waits: a slow or absent Redis must not slow down writing. */
    @Override
    public void publish(UUID documentId, long to, String message) {
        send(CHANNEL, documentId + " " + to + "\n" + (message == null ? "" : message));
    }

    private void send(String channel, String payload) {
        StatefulRedisConnection<String, String> connection = publisher;
        if (connection == null) {
            return;
        }
        try {
            connection.async().publish(channel, payload).exceptionally(e -> {
                LOG.debug("Could not publish to Redis", e);
                return null;
            });
        } catch (RedisException e) {
            LOG.debug("Could not publish to Redis", e);
        }
    }

    @Override
    public void close() {
        closed = true;
        if (subscriber != null) {
            subscriber.close();
        }
        if (publisher != null) {
            publisher.close();
        }
        client.shutdown();
    }
}
