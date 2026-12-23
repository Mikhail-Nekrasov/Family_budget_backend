-- A receipt cannot authenticate a session. Retain it independently of token expiry and logout.
CREATE TABLE mobile_erasure_receipt (
    digest VARCHAR(64) PRIMARY KEY,
    account_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE
);
CREATE INDEX mobile_receipts_by_account ON mobile_erasure_receipt(account_id);
INSERT INTO mobile_erasure_receipt(digest, account_id)
SELECT token_hash, user_id FROM mobile_refresh_token;
