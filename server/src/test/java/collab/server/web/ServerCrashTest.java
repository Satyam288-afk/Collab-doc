package collab.server.web;

import static org.junit.jupiter.api.Assertions.assertTrue;

import collab.server.CollabApplication;
import collab.server.log.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Runs the server as its own process, so that it can be killed without any chance to clean up. */
@Timeout(180)
class ServerCrashTest {

    private static Process startServer(int port) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                CollabApplication.class.getName(), "--server.port=" + port);
        builder.environment().putAll(Backend.environment(TestDatabase.shared()));
        Process server = builder
                .redirectErrorStream(true)
                .redirectOutput(Path.of("target", "crash-test-server.log").toFile())
                .start();
        Backend.await("the server listens", () -> {
            assertTrue(server.isAlive(), "server exited; see target/crash-test-server.log");
            try (Socket probe = new Socket("127.0.0.1", port)) {
                return probe.isConnected();
            } catch (IOException notYet) {
                return false;
            }
        });
        return server;
    }

    @Test
    void killingTheServerRepeatedlyLosesAndDuplicatesNothing() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Process server = startServer(port);
        List<ScriptedClient> clients = new ArrayList<>();
        AtomicBoolean editing = new AtomicBoolean(true);
        try (HikariDataSource pool = TestDatabase.connect()) {
            UUID document = Backend.createDocument(pool);
            for (int i = 0; i < 8; i++) {
                clients.add(new ScriptedClient(() -> port, Backend.TOKENS.issue(document), i).start());
            }
            Thread editor = new Thread(() -> {
                while (editing.get()) {
                    clients.forEach(ScriptedClient::editAtRandom);
                    try {
                        TimeUnit.MILLISECONDS.sleep(10);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            editor.start();
            for (int kill = 0; kill < 4; kill++) {
                Backend.await("everyone is editing live",
                        () -> clients.stream().allMatch(ScriptedClient::isReady));
                TimeUnit.MILLISECONDS.sleep(300);
                server.destroyForcibly().waitFor();
                server = startServer(port);
            }
            editing.set(false);
            editor.join();
            Backend.assertConverged(pool, document, clients);
            assertTrue(clients.stream().allMatch(client -> client.closeCodes().size() >= 4));
        } finally {
            editing.set(false);
            clients.forEach(ScriptedClient::stop);
            server.destroyForcibly();
        }
    }
}
