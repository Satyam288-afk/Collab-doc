package collab.server.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** A bare WebSocket. {@code onClose} runs exactly once, with code 1006 if the link just broke. */
final class RawSocket implements WebSocket.Listener {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final Consumer<String> onText;
    private final IntConsumer onClose;
    private final boolean reads;
    private final StringBuilder partial = new StringBuilder();
    private WebSocket socket;
    private CompletableFuture<?> lastSend = CompletableFuture.completedFuture(null);
    private boolean closed;

    private RawSocket(Consumer<String> onText, IntConsumer onClose, boolean reads) {
        this.onText = onText;
        this.onClose = onClose;
        this.reads = reads;
    }

    static RawSocket connect(int port, Consumer<String> onText, IntConsumer onClose) {
        return connect(port, onText, onClose, true);
    }

    static RawSocket connect(int port, Consumer<String> onText, IntConsumer onClose, boolean reads) {
        RawSocket raw = new RawSocket(onText, onClose, reads);
        raw.socket = HTTP.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), raw)
                .join();
        return raw;
    }

    /** The JDK client allows only one send at a time, so they are chained. */
    synchronized void send(String text) {
        lastSend = lastSend.handle((ok, error) -> null).thenCompose(ignored -> socket.sendText(text, true));
    }

    /** For sockets opened with {@code reads} false, which leave everything unread until now. */
    void startReading() {
        socket.request(Long.MAX_VALUE);
    }

    /** Drops the link without a closing handshake, like a lost network. */
    void abort() {
        socket.abort();
        finish(1006);
    }

    private void finish(int code) {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        onClose.accept(code);
    }

    @Override
    public void onOpen(WebSocket opened) {
        if (reads) {
            opened.request(Long.MAX_VALUE);
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean last) {
        partial.append(data);
        if (last) {
            String text = partial.toString();
            partial.setLength(0);
            onText.accept(text);
        }
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket from, int statusCode, String reason) {
        finish(statusCode);
        return null;
    }

    @Override
    public void onError(WebSocket from, Throwable error) {
        finish(1006);
    }
}
