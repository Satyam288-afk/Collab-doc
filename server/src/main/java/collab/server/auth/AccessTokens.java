package collab.server.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Issues and checks tokens of the form {@code documentId.userId.expirySeconds.signature}. The
 * server stores nothing about them, so one cannot be revoked before it expires.
 */
public final class AccessTokens {

    private static final int MIN_SECRET_BYTES = 32;
    private static final String ALGORITHM = "HmacSHA256";

    private final SecretKeySpec key;
    private final Duration lifetime;
    private final Clock clock;

    public AccessTokens(String secret, Duration lifetime, Clock clock) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException(
                    "the token secret must have at least " + MIN_SECRET_BYTES + " bytes");
        }
        this.key = new SecretKeySpec(bytes, ALGORITHM);
        this.lifetime = lifetime;
        this.clock = clock;
    }

    /** Grants access to a new user, whose ID is random and means nothing elsewhere. */
    public String issue(UUID documentId) {
        long expiry = clock.instant().plus(lifetime).getEpochSecond();
        String content = documentId + "." + UUID.randomUUID() + "." + expiry;
        return content + "." + sign(content);
    }

    public Optional<AccessGrant> verify(String token) {
        int end = token.lastIndexOf('.');
        if (end < 0) {
            return Optional.empty();
        }
        String content = token.substring(0, end);
        // Constant-time, so response timing does not reveal how much of a forged signature matches.
        if (!MessageDigest.isEqual(
                sign(content).getBytes(StandardCharsets.UTF_8),
                token.substring(end + 1).getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        // The signature is valid, so this server wrote the content and its parts are well formed.
        String[] parts = content.split("\\.");
        if (!clock.instant().isBefore(Instant.ofEpochSecond(Long.parseLong(parts[2])))) {
            return Optional.empty();
        }
        return Optional.of(new AccessGrant(UUID.fromString(parts[0]), parts[1]));
    }

    private String sign(String content) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(ALGORITHM + " is required of every Java platform", e);
        }
    }
}
