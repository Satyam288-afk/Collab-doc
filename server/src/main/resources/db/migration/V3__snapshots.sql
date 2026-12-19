-- Operations up to log_floor may have been deleted. A snapshot at or after it holds their effect.
ALTER TABLE documents ADD COLUMN log_floor bigint NOT NULL DEFAULT 0;

-- A document's full state after its first up_to_seq operations, deleted characters included, in
-- the format of SnapshotCodec. That format carries its own version and checksum.
CREATE TABLE snapshots (
    doc_id     uuid        NOT NULL REFERENCES documents (id),
    up_to_seq  bigint      NOT NULL,
    state      bytea       NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (doc_id, up_to_seq)
);
