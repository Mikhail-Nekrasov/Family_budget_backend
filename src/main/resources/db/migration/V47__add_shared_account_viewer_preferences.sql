CREATE TABLE shared_account_viewer_preference (
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    account_sync_id UUID NOT NULL,
    hidden BOOLEAN NOT NULL DEFAULT FALSE,
    archived_at TIMESTAMPTZ,
    PRIMARY KEY (user_id, account_sync_id)
);
