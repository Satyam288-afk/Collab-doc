CREATE TABLE documents (
    id         uuid        PRIMARY KEY,
    title      text        NOT NULL,
    head_seq   bigint      NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- server_seq is taken from documents.head_seq while that row is locked, never from a sequence:
-- sequence values can become visible out of order, and a reader would then skip operations.
CREATE TABLE operations (
    doc_id     uuid        NOT NULL REFERENCES documents (id),
    server_seq bigint      NOT NULL,
    replica_id uuid        NOT NULL,
    client_seq bigint      NOT NULL,
    payload    bytea       NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (doc_id, server_seq),
    UNIQUE (doc_id, replica_id, client_seq)
);

-- Decides what is a duplicate. Unlike the unique constraint above, it survives log truncation.
CREATE TABLE replica_progress (
    doc_id          uuid   NOT NULL REFERENCES documents (id),
    replica_id      uuid   NOT NULL,
    last_client_seq bigint NOT NULL,
    PRIMARY KEY (doc_id, replica_id)
);
