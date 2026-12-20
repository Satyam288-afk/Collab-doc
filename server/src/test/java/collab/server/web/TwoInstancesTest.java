package collab.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.server.log.TestDatabase;
import collab.server.redis.RedisFanout;
import collab.server.redis.TestRedis;
import collab.server.session.Fanout;
import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.RedisClient;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ConfigurableApplicationContext;

/** Two server instances on one database, with Redis carrying live operations between them. */
@Timeout(120)
class TwoInstancesTest {

    private static TestRedis redis;
    private static HikariDataSource pool;

    private final UUID document = Backend.createDocument(pool);
    private final List<ScriptedClient> clients = new ArrayList<>();
    private final List<ConfigurableApplicationContext> instances = new ArrayList<>();

    @BeforeAll
    static void start() {
        redis = new TestRedis();
        pool = TestDatabase.connect();
    }

    @AfterAll
    static void stop() {
        redis.close();
        pool.close();
    }

    @AfterEach
    void stopEverything() {
        clients.forEach(ScriptedClient::stop);
        instances.forEach(ConfigurableApplicationContext::close);
    }

    private ConfigurableApplicationContext instance(String pollInterval) {
        ConfigurableApplicationContext instance = Backend.start(TestDatabase.shared(),
                "--collab.redis-url=" + redis.url(),
                "--collab.head-poll-interval=" + pollInterval);
        instances.add(instance);
        return instance;
    }

    /**
     * Instances connect to Redis in the background after starting. Anything published before then
     * is lost, which only polling would make up for.
     */
    private static void awaitRedis(ConfigurableApplicationContext... instances)
            throws InterruptedException {
        for (ConfigurableApplicationContext instance : instances) {
            RedisFanout fanout = (RedisFanout) instance.getBean(Fanout.class);
            Backend.await("the instance is connected to Redis", fanout::isConnected);
        }
    }

    private ScriptedClient client(ConfigurableApplicationContext instance) {
        ScriptedClient client = new ScriptedClient(() -> Backend.port(instance),
                Backend.TOKENS.issue(document), clients.size()).start();
        clients.add(client);
        return client;
    }

    private void awaitReady() throws InterruptedException {
        Backend.await("all clients are ready",
                () -> clients.stream().allMatch(ScriptedClient::isReady));
    }

    /** Counts the fan-out messages about this test's document, as Redis delivers them. */
    private final class MessageCounter implements AutoCloseable {
        private final AtomicInteger count = new AtomicInteger();
        private final RedisClient client = RedisClient.create(redis.url());

        MessageCounter() {
            StatefulRedisPubSubConnection<String, String> connection = client.connectPubSub();
            connection.addListener(new RedisPubSubAdapter<>() {
                @Override
                public void message(String channel, String message) {
                    if (message.startsWith(document.toString())) {
                        count.incrementAndGet();
                    }
                }
            });
            connection.sync().subscribe("collab:operations");
        }

        boolean anyReceived() {
            return count.get() > 0;
        }

        @Override
        public void close() {
            client.shutdown();
        }
    }

    /**
     * With polling effectively off, a client that never writes can only learn of the other
     * instance's edits through Redis.
     */
    @Test
    void liveEditsCrossInstancesThroughRedis() throws Exception {
        ConfigurableApplicationContext first = instance("1h");
        ConfigurableApplicationContext second = instance("1h");
        awaitRedis(first, second);
        ScriptedClient writer = client(first);
        ScriptedClient otherWriter = client(second);
        ScriptedClient reader = client(second);
        awaitReady();

        long[] delays = new long[100];
        for (int i = 0; i < delays.length; i++) {
            long start = System.nanoTime();
            (i % 2 == 0 ? writer : otherWriter).editAtRandom();
            long edits = i + 1;
            Backend.await("the reader has edit " + edits, () -> reader.isSyncedAt(edits));
            delays[i] = System.nanoTime() - start;
        }
        Arrays.sort(delays);
        // Measured on one machine, through loopback: says nothing about real networks.
        System.out.printf("Edit to reader on the other instance: p50 %.1f ms, p95 %.1f ms, max %.1f ms%n",
                delays[49] / 1e6, delays[94] / 1e6, delays[99] / 1e6);

        for (int i = 0; i < 300; i++) {
            writer.editAtRandom();
            otherWriter.editAtRandom();
            TimeUnit.MILLISECONDS.sleep(1);
        }
        Backend.assertConverged(pool, document, clients);
        // Sessions that fail and recover would still converge, so that alone proves too little.
        clients.forEach(client -> assertEquals(List.of(), client.closeCodes()));
    }

    @Test
    void presenceCrossesInstancesAndReachesNewcomers() throws Exception {
        ConfigurableApplicationContext first = instance("1h");
        ConfigurableApplicationContext second = instance("1h");
        awaitRedis(first, second);
        ScriptedClient asha = client(first);
        ScriptedClient ben = client(second);
        awaitReady();
        asha.sendPresence("Asha");
        Backend.await("Ben sees Asha", () -> sees(ben, "\"name\":\"Asha\""));

        ScriptedClient late = client(second);
        awaitReady();
        Backend.await("a newcomer sees Asha", () -> sees(late, "\"name\":\"Asha\""));
        asha.stop();
        Backend.await("Ben sees Asha leave", () -> sees(ben, "\"gone\":true"));
    }

    private static boolean sees(ScriptedClient client, String fragment) {
        return client.presences().stream().anyMatch(presence -> presence.contains(fragment));
    }

    @Test
    void whileRedisIsCutOffPollingDeliversEditsAndRedisResumesAfterwards() throws Exception {
        ConfigurableApplicationContext first = instance("300ms");
        ConfigurableApplicationContext second = instance("300ms");
        ScriptedClient writer = client(first);
        client(second);
        awaitReady();
        writer.editAtRandom();
        Backend.assertConverged(pool, document, clients);

        redis.pause();
        try {
            for (int i = 0; i < 50; i++) {
                writer.editAtRandom();
            }
            Backend.assertConverged(pool, document, clients);
        } finally {
            redis.resume();
        }

        try (MessageCounter published = new MessageCounter()) {
            Backend.await("Redis carries messages again", () -> {
                writer.editAtRandom();
                return published.anyReceived();
            });
        }
        Backend.assertConverged(pool, document, clients);
    }

    @Test
    void instanceStartsWithoutRedisAndConnectsLater() throws Exception {
        redis.pause();
        ConfigurableApplicationContext alone;
        try {
            alone = instance("1h");
            ScriptedClient writer = client(alone);
            awaitReady();
            writer.editAtRandom();
            Backend.assertConverged(pool, document, clients);
        } finally {
            redis.resume();
        }
        try (MessageCounter published = new MessageCounter()) {
            ScriptedClient writer = clients.get(0);
            Backend.await("the instance has connected to Redis", () -> {
                writer.editAtRandom();
                return published.anyReceived();
            });
        }
        assertTrue(alone.isRunning());
    }
}
