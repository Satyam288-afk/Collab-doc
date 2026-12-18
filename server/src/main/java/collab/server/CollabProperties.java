package collab.server;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param tokenLifetime also limits how long someone can stay offline and still synchronise
 * @param helloTimeout how long a connection may stay open without authenticating
 * @param idleTimeout how long a silent client is kept; clients ping more often than this
 * @param maxUnreadChars how far a client may fall behind before it is disconnected
 */
@ConfigurationProperties("collab")
public record CollabProperties(
        String tokenSecret,
        @DefaultValue("30d") Duration tokenLifetime,
        @DefaultValue List<String> allowedOrigins,
        @DefaultValue("10s") Duration helloTimeout,
        @DefaultValue("45s") Duration idleTimeout,
        @DefaultValue("2000000") long maxUnreadChars) {
}
