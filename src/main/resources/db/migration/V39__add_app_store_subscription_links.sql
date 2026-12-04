CREATE TABLE app_store_subscription_link (
    environment VARCHAR(16) NOT NULL,
    original_transaction_id VARCHAR(32) NOT NULL,
    user_id BIGINT NOT NULL REFERENCES app_store_account_token(user_id) ON DELETE CASCADE,
    PRIMARY KEY (environment, original_transaction_id)
);
