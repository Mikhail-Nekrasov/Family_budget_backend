CREATE TABLE app_store_notification_receipt (
    notification_id UUID PRIMARY KEY,
    environment VARCHAR(16) NOT NULL,
    original_transaction_id VARCHAR(32) NOT NULL,
    FOREIGN KEY (environment, original_transaction_id)
        REFERENCES app_store_subscription_link (environment, original_transaction_id) ON DELETE CASCADE
);

CREATE INDEX idx_app_store_notification_subscription
    ON app_store_notification_receipt (environment, original_transaction_id);
