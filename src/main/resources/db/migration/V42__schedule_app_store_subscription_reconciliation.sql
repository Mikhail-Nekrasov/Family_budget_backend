ALTER TABLE app_store_subscription_link
    ADD COLUMN next_reconciliation_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp();

CREATE INDEX idx_app_store_subscription_reconciliation
    ON app_store_subscription_link (environment, next_reconciliation_at, original_transaction_id);
