package collab.server.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class RedisFanoutTest {

    private static TestRedis redis;

    private final UUID document = UUID.randomUUID();
    private final BlockingQueue<String> heard = new LinkedBlockingQueue<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    @BeforeAll
    static void start() {
        redis = new TestRedis();
    }

    @AfterAll
    static void stop() {
        redis.close();
    }

    @AfterEach
    void stopTimer() {
        timer.shutdownNow();
    }

    private RedisFanout connect(String url) {
        RedisFanout fanout = new RedisFanout(url, timer);
        fanout.start(new RedisFanout.Receiver() {
            @Override
            public void heard(UUID documentId, long to, String message) {
                if (documentId.equals(document)) {
                    heard.add(to + " " + message);
                }
            }

            @Override
            public void heardPresence(UUID documentId, String session, String message) {
                if (documentId.equals(document)) {
                    heard.add("presence " + session + " " + message);
                }
            }
        });
        return fanout;
    }

    /** Publishes until something arrives, since nothing says when a subscription is ready. */
    private String publishUntilHeard(RedisFanout fanout, long to, String message)
            throws InterruptedException {
        for (int attempt = 0; attempt < 200; attempt++) {
            fanout.publish(document, to, message);
            String received = heard.poll(100, TimeUnit.MILLISECONDS);
            if (received != null) {
                heard.clear();
                return received;
            }
        }
        throw new AssertionError("nothing arrived");
    }

    @Test
    void deliversPositionAndMessageExactlyIncludingNone() throws Exception {
        try (RedisFanout fanout = connect(redis.url())) {
            assertEquals("7 {\"ops\":\"a\\nb\"}", publishUntilHeard(fanout, 7, "{\"ops\":\"a\\nb\"}"));
            assertEquals("8 null", publishUntilHeard(fanout, 8, null));
        }
    }

    @Test
    void carriesPresenceOnItsOwnChannel() throws Exception {
        try (RedisFanout fanout = connect(redis.url())) {
            publishUntilHeard(fanout, 1, null);
            fanout.publishPresence(document, "s1", "{\"type\":\"presence\"}");
            assertEquals("presence s1 {\"type\":\"presence\"}", heard.poll(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void keepsTryingUntilRedisAcceptsAndRecoversAfterTheConnectionIsCut() throws Exception {
        try (TcpProxy proxy = new TcpProxy(URI.create(redis.url()).getPort());
                RedisFanout fanout = connect("redis://127.0.0.1:" + proxy.port())) {
            fanout.publish(document, 1, null);
            TimeUnit.SECONDS.sleep(3);
            proxy.open();
            assertEquals("2 null", publishUntilHeard(fanout, 2, null));

            proxy.cut();
            TimeUnit.MILLISECONDS.sleep(500);
            proxy.open();
            assertEquals("3 null", publishUntilHeard(fanout, 3, null));
        }
        assertEquals(List.of(), List.copyOf(heard));
    }

    @Test
    void ignoresMalformedMessages() throws Exception {
        try (RedisFanout fanout = connect(redis.url());
                var client = io.lettuce.core.RedisClient.create(redis.url()).connect()) {
            publishUntilHeard(fanout, 1, null);
            client.sync().publish(RedisFanout.CHANNEL, "nonsense");
            client.sync().publish(RedisFanout.CHANNEL, document + " x\n");
            assertEquals("2 null", publishUntilHeard(fanout, 2, null));
        }
    }
}
