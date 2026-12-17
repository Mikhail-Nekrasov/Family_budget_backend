ALTER TABLE mobile_refresh_token ADD COLUMN installation_hash VARCHAR(64);
CREATE UNIQUE INDEX mobile_user_installation ON mobile_refresh_token(user_id, installation_hash);
