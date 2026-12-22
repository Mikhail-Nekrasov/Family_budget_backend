ALTER TABLE users ADD COLUMN preferred_language VARCHAR(2);
CREATE TABLE known_installation (
    account_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    installation_hash VARCHAR(64) NOT NULL,
    seen_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (account_id, installation_hash)
);
INSERT INTO known_installation(account_id, installation_hash, seen_at)
SELECT user_id, installation_hash, last_seen FROM mobile_refresh_token WHERE installation_hash IS NOT NULL;
