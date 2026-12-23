CREATE TABLE IF NOT EXISTS sync_tombstone (
    user_id BIGINT NOT NULL,
    entity_type VARCHAR(30) NOT NULL,
    sync_id UUID NOT NULL,
    deleted_at TIMESTAMP WITH TIME ZONE NOT NULL
        DEFAULT CURRENT_TIMESTAMP,

    restore_token UUID DEFAULT RANDOM_UUID() NOT NULL,
    restore_snapshot TEXT,
    restored BOOLEAN DEFAULT FALSE NOT NULL,

    PRIMARY KEY (user_id, entity_type, sync_id),

    CHECK (
        entity_type IN ('ACCOUNT', 'CATEGORY', 'ENTRY', 'TRANSFER')
    )
);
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
CREATE TABLE IF NOT EXISTS known_installation(account_id BIGINT NOT NULL, installation_hash VARCHAR(64) NOT NULL, seen_at TIMESTAMP WITH TIME ZONE NOT NULL, PRIMARY KEY(account_id,installation_hash));
-- A receipt cannot authenticate a session. Retain it independently of token expiry and logout.
CREATE TABLE IF NOT EXISTS mobile_erasure_receipt (
    digest VARCHAR(64) PRIMARY KEY,
    account_id BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS mobile_receipts_by_account ON mobile_erasure_receipt(account_id);
