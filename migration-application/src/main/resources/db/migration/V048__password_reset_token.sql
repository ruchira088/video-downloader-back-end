-- Previous tokens were stored in plaintext and never delivered. Only the latest link may be used.
DELETE FROM credentials_reset_token;
ALTER TABLE credentials_reset_token ADD CONSTRAINT one_reset_per_user UNIQUE (user_id);
