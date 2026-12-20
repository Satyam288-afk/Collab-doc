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
 * @param redisUrl for example {@code redis://localhost:6379}; if empty, instances learn of each
 *     other's edits only by polling the database
 * @param snapshotEvery how many operations make a new snapshot worthwhile
 * @param retainedOperations how many recent operations are never deleted, so that clients that
 *     were away briefly catch up without a snapshot
 * @param compactionInterval how often each instance looks for documents to compact
 * @param compression whether WebSocket messages may be compressed (permessage-deflate). Each
 *     message is then compressed once per recipient, which costs CPU in proportion to fan-out
 * @param headPollInterval how often each open document is compared with the database, which is
 *     the longest a lost Redis message can delay an edit
 */
@ConfigurationProperties("collab")
public record CollabProperties(
        String tokenSecret,
        @DefaultValue("30d") Duration tokenLifetime,
        @DefaultValue List<String> allowedOrigins,
        @DefaultValue("10s") Duration helloTimeout,
        @DefaultValue("45s") Duration idleTimeout,
        @DefaultValue("2000000") long maxUnreadChars,
        @DefaultValue("") String redisUrl,
        @DefaultValue("1s") Duration headPollInterval,
        @DefaultValue("1000") long snapshotEvery,
        @DefaultValue("1000") long retainedOperations,
        @DefaultValue("30s") Duration compactionInterval,
        @DefaultValue("true") boolean compression) {
}
