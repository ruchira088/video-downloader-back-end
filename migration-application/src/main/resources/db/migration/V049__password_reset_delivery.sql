-- Links issued before PubSub have already been handed to the previous sender.
ALTER TABLE credentials_reset_token
    ADD COLUMN request_id VARCHAR(36) NOT NULL DEFAULT 'legacy',
    ADD COLUMN requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN delivered BOOLEAN NOT NULL DEFAULT TRUE;

UPDATE credentials_reset_token SET requested_at = created_at;
