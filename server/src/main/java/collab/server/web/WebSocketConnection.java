package collab.server.web;

import collab.server.auth.AccessGrant;
import collab.server.auth.AccessTokens;
import collab.server.protocol.ClientMessage;
import collab.server.protocol.MessageCodec;
import collab.server.protocol.ProtocolException;
import collab.server.session.ClientConnection;
import collab.server.session.CloseReason;
import collab.server.session.DocumentSessions;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** Connects one WebSocket to the document sessions. The container calls the {@code on} methods. */
final class WebSocketConnection implements ClientConnection {

    private static final Logger LOG = LoggerFactory.getLogger(WebSocketConnection.class);
    private static final int MAX_CLOSE_REASON = 120;
    private static final long MIN_PRESENCE_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private final WebSocketSession socket;
    private final DocumentSessions sessions;
    private final AccessTokens tokens;
    private final Executor pool;
    private final Executor outbound;
    private final long maxUnreadChars;
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final AtomicLong queuedChars = new AtomicLong();
    private final String id = UUID.randomUUID().toString();
    /** Only the container's thread for this connection reads and writes it. */
    private long lastPresenceNanos;
    private volatile AccessGrant grant;

    /** @param outbound runs tasks in order; it blocks while this client reads slowly */
    WebSocketConnection(
            WebSocketSession socket,
            DocumentSessions sessions,
            AccessTokens tokens,
            Executor pool,
            Executor outbound,
            long maxUnreadChars) {
        this.socket = socket;
        this.sessions = sessions;
        this.tokens = tokens;
        this.pool = pool;
        this.outbound = outbound;
        this.maxUnreadChars = maxUnreadChars;
    }

    void onMessage(String text) {
        try {
            ClientMessage message = MessageCodec.read(text);
            if (message instanceof ClientMessage.Hello hello) {
                onHello(hello);
            } else if (grant == null) {
                throw new ProtocolException("the first message must be hello");
            } else if (message instanceof ClientMessage.Submit submit) {
                sessions.submit(this, grant.documentId(), submit.operations());
            } else if (message instanceof ClientMessage.Presence presence) {
                onPresence(presence);
            } else {
                send(MessageCodec.pong());
            }
        } catch (ProtocolException e) {
            close(CloseReason.BAD_MESSAGE, e.getMessage());
        }
    }

    private void onHello(ClientMessage.Hello hello) throws ProtocolException {
        if (grant != null) {
            throw new ProtocolException("hello was already sent");
        }
        Optional<AccessGrant> verified = tokens.verify(hello.token());
        if (verified.isEmpty()) {
            close(CloseReason.UNAUTHORIZED, "invalid or expired token");
            return;
        }
        grant = verified.get();
        outbound.execute(() -> {
            try {
                sessions.join(this, grant.documentId(), hello.cursor(), hello.epoch());
            } catch (RuntimeException e) {
                LOG.warn("Could not open document {}", grant.documentId(), e);
                close(CloseReason.TRY_AGAIN, "storage problem");
            }
        });
    }

    /** Clients send at most a few per second. More would only cost everyone bandwidth, so are dropped. */
    private void onPresence(ClientMessage.Presence presence) {
        long now = System.nanoTime();
        if (now - lastPresenceNanos >= MIN_PRESENCE_INTERVAL_NANOS) {
            lastPresenceNanos = now;
            sessions.presence(this, grant.documentId(), MessageCodec.presence(id, presence));
        }
    }

    void onHelloTimeout() {
        if (grant == null) {
            close(CloseReason.UNAUTHORIZED, "no hello received");
        }
    }

    void onClosed() {
        open.set(false);
        if (grant != null) {
            sessions.leave(this, grant.documentId());
        }
    }

    @Override
    public String userId() {
        return grant.userId();
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public boolean isOpen() {
        return open.get();
    }

    @Override
    public void send(String message) {
        if (!isOpen()) {
            return;
        }
        if (queuedChars.addAndGet(message.length()) > maxUnreadChars) {
            close(CloseReason.TOO_SLOW, "too much unread data");
            return;
        }
        outbound.execute(() -> {
            sendAndWait(message);
            queuedChars.addAndGet(-message.length());
        });
    }

    @Override
    public void sendAndWait(String message) {
        if (!isOpen()) {
            return;
        }
        try {
            socket.sendMessage(new TextMessage(message));
        } catch (IOException | IllegalStateException e) {
            LOG.debug("Could not send to {}", socket.getId(), e);
            close(CloseReason.TOO_SLOW, "sending failed");
        }
    }

    @Override
    public void close(CloseReason reason, String detail) {
        if (!open.compareAndSet(true, false)) {
            return;
        }
        String text = detail.length() > MAX_CLOSE_REASON
                ? detail.substring(0, MAX_CLOSE_REASON) : detail;
        // Not on the outbound queue, which may be blocked on this very client.
        pool.execute(() -> {
            try {
                socket.close(new CloseStatus(reason.code(), text));
            } catch (IOException | IllegalStateException e) {
                LOG.debug("Could not close {} cleanly", socket.getId(), e);
            }
        });
    }
}
