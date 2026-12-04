CREATE TABLE group_subscription_entitlement (
    user_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    valid_until TIMESTAMPTZ NOT NULL
);
