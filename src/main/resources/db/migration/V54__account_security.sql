ALTER TABLE users ADD COLUMN registered_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE users ADD COLUMN security_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE mobile_refresh_token ADD COLUMN device_id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE mobile_refresh_token ADD COLUMN device_name VARCHAR(100) NOT NULL DEFAULT 'Mobile';
ALTER TABLE mobile_refresh_token ADD COLUMN last_seen TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP;
CREATE UNIQUE INDEX mobile_device ON mobile_refresh_token(device_id);
CREATE INDEX mobile_user ON mobile_refresh_token(user_id);
CREATE TABLE IF NOT EXISTS auth_limit (
 bucket VARCHAR(64) PRIMARY KEY, attempts INTEGER NOT NULL, until_ms BIGINT NOT NULL, updated_ms BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS auth_delivery (bucket VARCHAR(64) NOT NULL, sent_ms BIGINT NOT NULL);
CREATE INDEX IF NOT EXISTS auth_delivery_idx ON auth_delivery(bucket,sent_ms);
CREATE TABLE IF NOT EXISTS auth_proof (
 id UUID PRIMARY KEY, purpose VARCHAR(12) NOT NULL, account_id BIGINT NOT NULL, destination VARCHAR(254) NOT NULL,
 version_no BIGINT NOT NULL, digest VARCHAR(64) NOT NULL, expires_ms BIGINT NOT NULL, attempts INTEGER NOT NULL,
 verified BOOLEAN NOT NULL, UNIQUE(account_id,purpose)
);
CREATE TABLE IF NOT EXISTS erased_device (digest VARCHAR(64) PRIMARY KEY);
