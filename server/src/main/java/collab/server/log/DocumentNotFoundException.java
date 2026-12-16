package collab.server.log;

import java.util.UUID;

public final class DocumentNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    DocumentNotFoundException(UUID documentId) {
        super("no such document: " + documentId);
    }
}
