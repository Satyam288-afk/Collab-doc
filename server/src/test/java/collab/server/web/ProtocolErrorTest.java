package collab.server.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.server.auth.AccessTokens;
import collab.server.log.OperationLog;
import collab.server.log.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(60)
class ProtocolErrorTest {

    private static final String A = "0a0a0a0a-0000-4000-8000-000000000000";
    private static final String B = "0b0b0b0b-0000-4000-8000-000000000000";

    private static ConfigurableApplicationContext application;
    private static HikariDataSource pool;

    private final UUID document = Backend.createDocument(pool);
    private final String token = Backend.TOKENS.issue(document);

    /** Messages and close codes in the order they arrive, so tests can assert exact exchanges. */
    private static final class Conversation {
        private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        private final RawSocket socket = RawSocket.connect(Backend.port(application),
                events::add, code -> events.add("closed " + code));

        Conversation send(String text) {
            socket.send(text);
            return this;
        }

        Conversation expect(String expected) throws InterruptedException {
            String actual = events.poll(10, TimeUnit.SECONDS);
            assertTrue(actual != null && actual.startsWith(expected),
                    "expected " + expected + " but got " + actual);
            return this;
        }
    }

    @BeforeAll
    static void startServer() {
        application = Backend.start(TestDatabase.shared(),
                "--collab.hello-timeout=500ms", "--collab.idle-timeout=1s",
                "--COLLAB_ALLOWED_ORIGINS=https://editor.example");
        pool = TestDatabase.connect();
    }

    @AfterAll
    static void stopServer() {
        application.close();
        pool.close();
    }

    private static String hello(String token, long cursor, int epoch) {
        return "{\"type\":\"hello\",\"protocol\":1,\"token\":\"" + token + "\",\"cursor\":" + cursor
                + ",\"epoch\":" + epoch + "}";
    }

    private Conversation ready(String withToken) throws InterruptedException {
        return new Conversation().send(hello(withToken, 0, 0));
    }

    private static String insert(String replica, long seq, long counter, String origin, String text) {
        return "{\"type\":\"ops\",\"replicas\":[\"" + replica + "\",\"" + A + "\"],\"ops\":[{\"by\":0,\"seq\":"
                + seq + ",\"type\":\"insert\",\"id\":[" + counter + ",0],\"origin\":" + origin
                + ",\"text\":\"" + text + "\"}]}";
    }

    private long head() {
        return new OperationLog(pool).headSeq(document);
    }

    @Test
    void onlyAValidTokenOpensADocument() throws Exception {
        AccessTokens expired = new AccessTokens(
                Backend.SECRET, Duration.ofSeconds(-1), Clock.systemUTC());
        ready("nonsense").expect("closed 4401");
        ready(expired.issue(document)).expect("closed 4401");
        ready(token).expect("{\"type\":\"ready\",\"seq\":0,\"epoch\":1}");
    }

    @Test
    void helloMustComeFirstOnceAndInTime() throws Exception {
        new Conversation().send("{\"type\":\"ping\"}").expect("closed 4400");
        new Conversation().send(insert(A, 1, 1, "null", "x")).expect("closed 4400");
        new Conversation().expect("closed 4401");
        ready(token).expect("{\"type\":\"ready\"").send(hello(token, 0, 0)).expect("closed 4400");
        assertEquals(0, head());
    }

    @Test
    void silentClientIsDroppedButAPingingOneStays() throws Exception {
        Conversation silent = ready(token).expect("{\"type\":\"ready\"");
        Conversation pinging = ready(token).expect("{\"type\":\"ready\"");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (silent.events.isEmpty() && System.nanoTime() < deadline) {
            pinging.send("{\"type\":\"ping\"}").expect("{\"type\":\"pong\"}");
            TimeUnit.MILLISECONDS.sleep(200);
        }
        silent.expect("closed");
        pinging.send("{\"type\":\"ping\"}").expect("{\"type\":\"pong\"}");
    }

    @Test
    void impossibleOperationsAreRefusedAndNeverStored() throws Exception {
        ready(token).expect("{\"type\":\"ready\"")
                .send(insert(A, 1, 1, "null", "ab"))
                .expect("{\"type\":\"ops\",\"from\":1,");
        String[] refused = {
            insert(B, 1, 10, "[9,1]", "x"),     // unknown origin
            insert(B, 1, 4, "[2,1]", "x"),      // counter skips ahead
            "{\"type\":\"ops\",\"replicas\":[\"" + B + "\",\"" + A + "\"],\"ops\":[{\"by\":0,\"seq\":1,"
                    + "\"type\":\"delete\",\"ranges\":[[2,1,2]]}]}"};
        for (String message : refused) {
            ready(token).expect("{\"type\":\"ops\"").expect("{\"type\":\"ready\"")
                    .send(message).expect("closed 4422");
        }
        assertEquals(1, head());
        ready(token).expect("{\"type\":\"ops\"").expect("{\"type\":\"ready\"")
                .send(insert(A, 2, 1, "null", "zz")).expect("closed 4422");   // reuses an ID
        assertEquals(1, head());
    }

    @Test
    void anotherUsersReplicaCannotBeUsed() throws Exception {
        ready(token).expect("{\"type\":\"ready\"")
                .send(insert(A, 1, 1, "null", "a")).expect("{\"type\":\"ops\"");
        ready(Backend.TOKENS.issue(document)).expect("{\"type\":\"ops\"").expect("{\"type\":\"ready\"")
                .send(insert(A, 2, 2, "[1,1]", "b")).expect("closed 4422");
        assertEquals(1, head());
    }

    @Test
    void duplicatesAndGapsAreAnsweredWithProgress() throws Exception {
        String progress = "{\"type\":\"progress\",\"replica\":\"" + A + "\",\"clientSeq\":1}";
        ready(token).expect("{\"type\":\"ready\"")
                .send(insert(A, 1, 1, "null", "a")).expect("{\"type\":\"ops\",\"from\":1,")
                .send(insert(A, 1, 1, "null", "a")).expect(progress)
                .send(insert(A, 3, 3, "[1,1]", "c")).expect(progress)
                .send(insert(A, 2, 2, "[1,1]", "b")).expect("{\"type\":\"ops\",\"from\":2,");
    }

    /** The second operation refers to the first, which is refused because of a gap. */
    @Test
    void operationDependingOnARefusedOneIsNotStored() throws Exception {
        ready(token).expect("{\"type\":\"ready\"").send(
                "{\"type\":\"ops\",\"replicas\":[\"" + A + "\",\"" + B + "\"],\"ops\":["
                + "{\"by\":0,\"seq\":2,\"type\":\"insert\",\"id\":[1,0],\"origin\":null,\"text\":\"a\"},"
                + "{\"by\":1,\"seq\":1,\"type\":\"insert\",\"id\":[2,1],\"origin\":[1,0],\"text\":\"b\"}]}")
                .expect("closed 4422");
        assertEquals(0, head());
    }

    @Test
    void cursorFromAnotherHistoryIsReset() throws Exception {
        ready(token).expect("{\"type\":\"ready\"")
                .send(insert(A, 1, 1, "null", "a")).expect("{\"type\":\"ops\"");
        new Conversation().send(hello(token, 1, 1)).expect("{\"type\":\"ready\",\"seq\":1");
        new Conversation().send(hello(token, 2, 1)).expect("closed 4409");
        new JdbcTemplate(pool).update("UPDATE documents SET log_epoch = 2 WHERE id = ?", document);
        new Conversation().send(hello(token, 1, 1)).expect("closed 4409");
    }

    @Test
    void onlyAllowedWebsitesMayConnect() {
        assertThrows(CompletionException.class, () -> connectFrom("https://evil.example"));
        connectFrom("https://editor.example").abort();
    }

    private static WebSocket connectFrom(String origin) {
        return HttpClient.newHttpClient().newWebSocketBuilder().header("Origin", origin)
                .buildAsync(URI.create("ws://127.0.0.1:" + Backend.port(application) + "/ws"),
                        new WebSocket.Listener() { })
                .join();
    }

    @Test
    void documentsAreCreatedAndSharedOverHttp() throws Exception {
        HttpResponse<String> created = post("", "{\"title\":\"Notes\"}", "");
        assertEquals(201, created.statusCode());
        var access = new JsonMapper().readTree(created.body());
        String path = "/" + access.get("documentId").asString() + "/tokens";
        String owner = access.get("token").asString();

        HttpResponse<String> invited = post(path, "", "Bearer " + owner);
        assertEquals(201, invited.statusCode());
        ready(new JsonMapper().readTree(invited.body()).get("token").asString())
                .expect("{\"type\":\"ready\"");

        assertEquals(401, post(path, "", "").statusCode());
        assertEquals(401, post(path, "", "Bearer " + token).statusCode());
        assertEquals(400, post("", "{\"title\":\" \"}", "").statusCode());
    }

    @Test
    void presenceFloodsAreThinnedOut() throws Exception {
        Conversation sender = ready(token).expect("{\"type\":\"ready\"");
        Conversation receiver = ready(token).expect("{\"type\":\"ready\"");
        String presence = "{\"type\":\"presence\",\"name\":\"a\",\"replica\":\"" + A
                + "\",\"anchor\":null,\"head\":null}";
        for (int i = 0; i < 20; i++) {
            sender.send(presence);
        }
        receiver.expect("{\"type\":\"presence\"");
        TimeUnit.MILLISECONDS.sleep(500);
        // Sending takes a few milliseconds, and at most one per 50 milliseconds passes.
        assertTrue(receiver.events.size() < 5, receiver.events.toString());
        sender.send("{\"type\":\"presence\",\"name\":5}").expect("closed 4400");
    }

    @Test
    void onlySomeoneWithAccessCanReadTheTitle() throws Exception {
        JsonNode created = new JsonMapper().readTree(post("", "{\"title\":\" Été \"}", "").body());
        String path = "/" + created.get("documentId").asString();

        HttpResponse<String> described = get(path, "Bearer " + created.get("token").asString());
        assertEquals(200, described.statusCode());
        assertEquals("Été", new JsonMapper().readTree(described.body()).get("title").asString());

        assertEquals(401, get(path, "").statusCode());
        assertEquals(401, get(path, "Bearer " + token).statusCode());
    }

    private static HttpResponse<String> post(String path, String body, String authorization)
            throws Exception {
        return send(path, "POST", HttpRequest.BodyPublishers.ofString(body), authorization);
    }

    private static HttpResponse<String> get(String path, String authorization) throws Exception {
        return send(path, "GET", HttpRequest.BodyPublishers.noBody(), authorization);
    }

    private static HttpResponse<String> send(
            String path, String method, HttpRequest.BodyPublisher body, String authorization)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + Backend.port(application) + "/api/documents" + path))
                .header("Content-Type", "application/json")
                .method(method, body);
        if (!authorization.isEmpty()) {
            request.header("Authorization", authorization);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
