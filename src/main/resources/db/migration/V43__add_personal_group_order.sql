CREATE TABLE user_group_order (
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    archived BOOLEAN NOT NULL,
    group_ids JSONB NOT NULL,
    PRIMARY KEY (user_id, archived)
);
