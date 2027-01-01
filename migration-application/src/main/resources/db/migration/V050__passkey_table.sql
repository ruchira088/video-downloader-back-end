-- Binary values are base64url text without padding. A credential ID has at most 1,023 bytes, which is 1,364 characters.
CREATE TABLE passkey(
    credential_id VARCHAR(1400) NOT NULL,
    user_id VARCHAR(127) NOT NULL,
    public_key TEXT NOT NULL,
    signature_count BIGINT NOT NULL,
    backup_eligible BOOLEAN NOT NULL,
    backed_up BOOLEAN NOT NULL,
    transports VARCHAR(255) NOT NULL,
    name VARCHAR(100) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_used_at TIMESTAMP WITH TIME ZONE,

    PRIMARY KEY (credential_id),
    CONSTRAINT fk_passkey_user_id FOREIGN KEY (user_id) REFERENCES api_user(id)
);

CREATE INDEX idx_passkey_user_id ON passkey(user_id);
