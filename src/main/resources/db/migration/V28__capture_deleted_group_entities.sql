CREATE TABLE group_deleted_entity (
    group_id BIGINT NOT NULL REFERENCES budget_group(id) ON DELETE CASCADE,
    entity_type VARCHAR(16) NOT NULL CHECK (entity_type IN ('ACCOUNT','CATEGORY','ENTRY','TRANSFER')),
    entity_id BIGINT NOT NULL,
    sync_id UUID NOT NULL,
    version BIGINT NOT NULL CHECK (version >= 0),
    snapshot JSONB NOT NULL,
    deleted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    restored BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (group_id, entity_type, entity_id)
);
CREATE INDEX idx_group_deleted_sync ON group_deleted_entity(entity_type, sync_id);

CREATE FUNCTION capture_deleted_group_entity() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    snapshot JSONB := to_jsonb(OLD);
    group_key BIGINT := (snapshot->>'group_id')::BIGINT;
    record_key BIGINT;
    grants JSONB;
BEGIN
    -- Cascading deletion of a never-used group does not leave orphan snapshots.
    IF group_key IS NULL OR NOT EXISTS (SELECT 1 FROM budget_group WHERE id = group_key) THEN
        RETURN OLD;
    END IF;
    record_key := COALESCE((snapshot->>'id')::BIGINT,
        (snapshot->>'account_id')::BIGINT, (snapshot->>'category_id')::BIGINT);
    IF TG_TABLE_NAME = 'account' THEN
        SELECT COALESCE(jsonb_agg(jsonb_build_object('membership_id', p.membership_id,
            'own_operations', p.own_operations, 'other_operations', p.other_operations)), '[]'::jsonb)
        INTO grants FROM group_account_operation_permission p
        JOIN group_membership m ON m.id = p.membership_id
        WHERE p.account_id = record_key AND m.group_id = group_key;
        snapshot := snapshot || jsonb_build_object('operation_permissions', grants);
    END IF;
    INSERT INTO group_deleted_entity(group_id, entity_type, entity_id, sync_id, version, snapshot)
        VALUES (group_key, upper(TG_TABLE_NAME), record_key, OLD.sync_id, COALESCE(OLD.version, 0), snapshot)
    ON CONFLICT (group_id, entity_type, entity_id) DO UPDATE SET
        sync_id = excluded.sync_id, version = excluded.version, snapshot = excluded.snapshot,
        deleted_at = clock_timestamp(), restored = FALSE;
    RETURN OLD;
END;
$$;
CREATE TRIGGER group_capture_deleted_account BEFORE DELETE ON account
    FOR EACH ROW EXECUTE FUNCTION capture_deleted_group_entity();
CREATE TRIGGER group_capture_deleted_category BEFORE DELETE ON category
    FOR EACH ROW EXECUTE FUNCTION capture_deleted_group_entity();
CREATE TRIGGER group_capture_deleted_entry BEFORE DELETE ON entry
    FOR EACH ROW EXECUTE FUNCTION capture_deleted_group_entity();
CREATE TRIGGER group_capture_deleted_transfer BEFORE DELETE ON transfer
    FOR EACH ROW EXECUTE FUNCTION capture_deleted_group_entity();

-- V27 already retained complete financial operation states in its immutable journal.
-- Reconstruct only records still absent. Missing pre-V28 account/category metadata is not invented.
INSERT INTO group_deleted_entity(group_id, entity_type, entity_id, sync_id, version, snapshot, deleted_at)
SELECT e.group_id, 'ENTRY', e.entity_id, e.entity_sync_id, (e.before_state::jsonb->>'version')::BIGINT,
    jsonb_build_object('id', e.entity_id, 'group_id', e.group_id, 'sync_id', e.entity_sync_id,
        'version', e.before_state::jsonb->'version', 'title', e.before_state::jsonb->'title',
        'type', e.before_state::jsonb->'type', 'amount', e.before_state::jsonb->'amount',
        'date_time', e.before_state::jsonb->'dateTime', 'description', e.before_state::jsonb->'description',
        'account_id', e.before_state::jsonb->'accountId', 'category_id', e.before_state::jsonb->'categoryId',
        'created_by', e.before_state::jsonb->'createdByUserId', 'recorded_at', e.before_state::jsonb->'recordedAt',
        'last_edited_by', e.before_state::jsonb->'lastEditedByUserId'), e.occurred_at
FROM group_audit_event e
WHERE e.action = 'ENTRY_DELETE' AND e.before_state IS NOT NULL
    AND e.before_state::jsonb ? 'version'
    AND NOT EXISTS (SELECT 1 FROM entry live WHERE live.id = e.entity_id)
    AND NOT EXISTS (SELECT 1 FROM group_audit_event newer WHERE newer.group_id = e.group_id
        AND newer.entity_id = e.entity_id AND newer.action = 'ENTRY_DELETE' AND newer.id > e.id);

INSERT INTO group_deleted_entity(group_id, entity_type, entity_id, sync_id, version, snapshot, deleted_at)
SELECT e.group_id, 'TRANSFER', e.entity_id, e.entity_sync_id, (e.before_state::jsonb->>'version')::BIGINT,
    jsonb_build_object('id', e.entity_id, 'group_id', e.group_id, 'sync_id', e.entity_sync_id,
        'version', e.before_state::jsonb->'version', 'from_account_id', e.before_state::jsonb->'fromAccountId',
        'to_account_id', e.before_state::jsonb->'toAccountId', 'amount', e.before_state::jsonb->'amount',
        'target_amount', e.before_state::jsonb->'targetAmount',
        'source_currency_code', e.before_state::jsonb->'sourceCurrencyCode',
        'target_currency_code', e.before_state::jsonb->'targetCurrencyCode',
        'date_time', e.before_state::jsonb->'dateTime', 'description', e.before_state::jsonb->'description',
        'created_by', e.before_state::jsonb->'createdByUserId', 'recorded_at', e.before_state::jsonb->'recordedAt'), e.occurred_at
FROM group_audit_event e
WHERE e.action = 'TRANSFER_DELETE' AND e.before_state IS NOT NULL
    AND e.before_state::jsonb ? 'version'
    AND NOT EXISTS (SELECT 1 FROM transfer live WHERE live.id = e.entity_id)
    AND NOT EXISTS (SELECT 1 FROM group_audit_event newer WHERE newer.group_id = e.group_id
        AND newer.entity_id = e.entity_id AND newer.action = 'TRANSFER_DELETE' AND newer.id > e.id);
