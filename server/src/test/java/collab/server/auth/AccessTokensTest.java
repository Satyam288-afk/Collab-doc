package collab.server.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccessTokensTest {

    private static final String SECRET = "a-test-secret-with-at-least-32-bytes";
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");

    private final UUID document = UUID.randomUUID();

    private static AccessTokens at(Instant time, String secret) {
        return new AccessTokens(secret, Duration.ofHours(1), Clock.fixed(time, ZoneOffset.UTC));
    }

    @Test
    void grantsAccessToOneDocumentUntilItExpires() {
        String token = at(NOW, SECRET).issue(document);
        assertEquals(document, at(NOW, SECRET).verify(token).orElseThrow().documentId());
        assertEquals(Optional.empty(), at(NOW.plusSeconds(3_600), SECRET).verify(token));
        assertEquals(document,
                at(NOW.plusSeconds(3_599), SECRET).verify(token).orElseThrow().documentId());
    }

    @Test
    void everyTokenIsANewUser() {
        AccessTokens tokens = at(NOW, SECRET);
        assertNotEquals(tokens.verify(tokens.issue(document)), tokens.verify(tokens.issue(document)));
    }

    @Test
    void anyChangedCharacterInvalidatesTheToken() {
        AccessTokens tokens = at(NOW, SECRET);
        String token = tokens.issue(document);
        for (int i = 0; i < token.length(); i++) {
            char changed = token.charAt(i) == '1' ? '2' : '1';
            String forged = token.substring(0, i) + changed + token.substring(i + 1);
            assertEquals(Optional.empty(), tokens.verify(forged), "position " + i);
        }
        assertEquals(Optional.empty(), at(NOW, SECRET + "!").verify(token));
        assertEquals(Optional.empty(), tokens.verify(""));
        assertEquals(Optional.empty(), tokens.verify("..."));
    }

    @Test
    void shortSecretsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> at(NOW, "short"));
    }
}
