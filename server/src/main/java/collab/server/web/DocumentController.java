package collab.server.web;

import collab.server.auth.AccessTokens;
import collab.server.log.OperationLog;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Creates documents and shares them. Anyone who can edit a document can invite someone else. */
@RestController
@RequestMapping("/api/documents")
class DocumentController {

    private static final int MAX_TITLE = 200;
    private static final String BEARER = "Bearer ";

    record NewDocument(String title) {
    }

    record Access(UUID documentId, String token) {
    }

    record DocumentInfo(UUID documentId, String title) {
    }

    private final OperationLog log;
    private final AccessTokens tokens;

    DocumentController(OperationLog log, AccessTokens tokens) {
        this.log = log;
        this.tokens = tokens;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Access create(@RequestBody NewDocument document) {
        String title = document.title();
        if (title == null || title.isBlank() || title.length() > MAX_TITLE) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "title must have 1 to " + MAX_TITLE + " characters");
        }
        UUID documentId = UUID.randomUUID();
        log.createDocument(documentId, title.strip());
        return new Access(documentId, tokens.issue(documentId));
    }

    @PostMapping("/{documentId}/tokens")
    @ResponseStatus(HttpStatus.CREATED)
    Access invite(
            @PathVariable UUID documentId,
            @RequestHeader(value = "Authorization", defaultValue = "") String authorization) {
        requireAccess(documentId, authorization);
        return new Access(documentId, tokens.issue(documentId));
    }

    @GetMapping("/{documentId}")
    DocumentInfo describe(
            @PathVariable UUID documentId,
            @RequestHeader(value = "Authorization", defaultValue = "") String authorization) {
        requireAccess(documentId, authorization);
        return new DocumentInfo(documentId, log.title(documentId));
    }

    private void requireAccess(UUID documentId, String authorization) {
        boolean allowed = authorization.startsWith(BEARER)
                && tokens.verify(authorization.substring(BEARER.length()))
                        .filter(grant -> grant.documentId().equals(documentId))
                        .isPresent();
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }
}
