CREATE TABLE app_store_account_token (
    user_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    token UUID NOT NULL UNIQUE
);
