package collab.server.auth;

import java.util.UUID;

/** Permission for one user to read and edit one document. */
public record AccessGrant(UUID documentId, String userId) {
}
