package collab.server.web;

import collab.server.CollabProperties;
import collab.server.auth.AccessTokens;
import collab.server.session.DocumentSessions;
import collab.server.session.SerialExecutor;
import jakarta.websocket.Session;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

final class CollabWebSocketHandler extends TextWebSocketHandler {

    private static final String CONNECTION = "collab.connection";
    private static final long BLOCKING_SEND_TIMEOUT_MS = 5_000;

    private final DocumentSessions sessions;
    private final AccessTokens tokens;
    private final CollabProperties properties;
    private final ExecutorService connectionPool;
    private final ScheduledExecutorService timer;

    CollabWebSocketHandler(
            DocumentSessions sessions,
            AccessTokens tokens,
            CollabProperties properties,
            ExecutorService connectionPool,
            ScheduledExecutorService timer) {
        this.sessions = sessions;
        this.tokens = tokens;
        this.properties = properties;
        this.connectionPool = connectionPool;
        this.timer = timer;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) {
        if (socket instanceof StandardWebSocketSession standard) {
            // Tomcat settings. A dead peer sends nothing, so only silence can reveal it.
            Map<String, Object> settings =
                    standard.getNativeSession(Session.class).getUserProperties();
            settings.put("org.apache.tomcat.websocket.READ_IDLE_TIMEOUT_MS",
                    properties.idleTimeout().toMillis());
            settings.put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT",
                    BLOCKING_SEND_TIMEOUT_MS);
        }
        WebSocketConnection connection = new WebSocketConnection(
                socket, sessions, tokens, connectionPool, new SerialExecutor(connectionPool),
                properties.maxUnreadChars());
        socket.getAttributes().put(CONNECTION, connection);
        timer.schedule(connection::onHelloTimeout,
                properties.helloTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        connectionOf(socket).onMessage(message.getPayload());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        connectionOf(socket).onClosed();
    }

    private static WebSocketConnection connectionOf(WebSocketSession socket) {
        return (WebSocketConnection) socket.getAttributes().get(CONNECTION);
    }
}
