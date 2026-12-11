CREATE FUNCTION pause_archived_personal_account_shares() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.archived_at IS NOT NULL THEN
        WITH paused AS (
            UPDATE personal_share SET active = FALSE, version = version + 1
            WHERE source_account_id = NEW.account_id AND active RETURNING id
        )
        UPDATE personal_share_period SET closed_at = GREATEST(clock_timestamp(), opened_at)
        WHERE share_id IN (SELECT id FROM paused) AND closed_at IS NULL;
    ELSE
        WITH resumed AS (
            UPDATE personal_share share
            SET active = TRUE, version = share.version + 1,
                account_name = NEW.name, currency_code = NEW.currency_code, icon_key = NEW.icon_key
            FROM group_account_access grant_row JOIN budget_group g ON g.id = grant_row.group_id
            WHERE share.source_account_id = NEW.account_id AND NOT share.active
              AND grant_row.account_id = NEW.account_id AND share.group_id = g.id AND g.archived_at IS NULL
              AND EXISTS (SELECT 1 FROM group_membership m WHERE m.group_id = g.id AND m.user_id = share.owner_id)
            RETURNING share.id
        )
        INSERT INTO personal_share_period (share_id, opened_at)
        SELECT id, clock_timestamp() FROM resumed;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER pause_archived_personal_account_shares
AFTER UPDATE OF archived_at ON account FOR EACH ROW
WHEN (OLD.archived_at IS DISTINCT FROM NEW.archived_at AND NEW.user_id IS NOT NULL)
EXECUTE FUNCTION pause_archived_personal_account_shares();

-- Close active periods left behind by accounts archived before this migration.
WITH paused AS (
    UPDATE personal_share share SET active = FALSE, version = share.version + 1
    FROM account a WHERE share.source_account_id = a.account_id AND a.archived_at IS NOT NULL AND share.active
    RETURNING share.id
)
UPDATE personal_share_period p SET closed_at = GREATEST(p.opened_at, statement_timestamp())
FROM paused WHERE p.share_id = paused.id AND p.closed_at IS NULL;
