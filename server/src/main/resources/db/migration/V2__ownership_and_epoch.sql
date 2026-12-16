-- The first user to write with a replica ID owns it. Two writers sharing one would corrupt the
-- document, because they would give different characters the same identity.
ALTER TABLE replica_progress ADD COLUMN user_id text NOT NULL;

-- Increment after restoring the database to an earlier state: sequence numbers are then reused, so
-- every cursor held by a client has lost its meaning.
ALTER TABLE documents ADD COLUMN log_epoch integer NOT NULL DEFAULT 1;
