ALTER TABLE app_store_subscription_link ADD COLUMN valid_until TIMESTAMPTZ;

CREATE INDEX idx_app_store_subscription_access
    ON app_store_subscription_link (user_id, environment, valid_until)
    WHERE valid_until IS NOT NULL;
