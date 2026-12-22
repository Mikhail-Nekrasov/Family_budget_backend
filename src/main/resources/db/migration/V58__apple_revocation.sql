ALTER TABLE users ADD COLUMN apple_revoked_at_ms BIGINT NOT NULL DEFAULT 0;
ALTER TABLE mobile_refresh_token ADD COLUMN apple_login_ms BIGINT;
