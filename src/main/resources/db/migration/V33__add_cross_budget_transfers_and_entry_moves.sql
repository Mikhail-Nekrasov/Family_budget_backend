ALTER TABLE transfer ADD COLUMN bridge_group_id BIGINT REFERENCES budget_group(id);
ALTER TABLE transfer ADD CONSTRAINT ck_transfer_context CHECK (bridge_group_id IS NULL OR group_id IS NULL);
CREATE INDEX idx_transfer_bridge_group ON transfer(bridge_group_id) WHERE bridge_group_id IS NOT NULL;
CREATE TABLE context_transfer_tombstone (
    group_id BIGINT NOT NULL REFERENCES budget_group(id),
    sync_id UUID NOT NULL PRIMARY KEY,
    version BIGINT NOT NULL,
    snapshot JSONB NOT NULL,
    restored BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE OR REPLACE FUNCTION validate_financial_group_scope() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE first_group BIGINT; second_group BIGINT;
BEGIN
 IF TG_TABLE_NAME='entry' THEN
   SELECT group_id INTO first_group FROM account WHERE account_id=NEW.account_id;
   SELECT group_id INTO second_group FROM category WHERE category_id=NEW.category_id;
 ELSE
   SELECT group_id INTO first_group FROM account WHERE account_id=NEW.from_account_id;
   SELECT group_id INTO second_group FROM account WHERE account_id=NEW.to_account_id;
   IF NEW.bridge_group_id IS NOT NULL THEN
     IF NEW.group_id IS NOT NULL OR (first_group IS NOT NULL AND first_group<>NEW.bridge_group_id)
         OR (second_group IS NOT NULL AND second_group<>NEW.bridge_group_id)
         OR (first_group IS NOT NULL AND second_group IS NOT NULL) THEN
       RAISE EXCEPTION 'Invalid cross-budget transfer scope' USING ERRCODE='23514';
     END IF;
     RETURN NEW;
   END IF;
 END IF;
 IF first_group IS DISTINCT FROM NEW.group_id OR second_group IS DISTINCT FROM NEW.group_id THEN
   RAISE EXCEPTION 'Financial record references a different budget scope' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END;
$$;
CREATE FUNCTION protect_bridge_context() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.bridge_group_id IS DISTINCT FROM OLD.bridge_group_id AND NOT (
     OLD.bridge_group_id IS NULL AND OLD.group_id IS NULL
     AND NEW.bridge_group_id::TEXT=COALESCE(current_setting('app.cross_group',TRUE),'')) THEN
   RAISE EXCEPTION 'Transfer context is immutable' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER bridge_context_immutable BEFORE UPDATE ON transfer FOR EACH ROW EXECUTE FUNCTION protect_bridge_context();
CREATE FUNCTION capture_bridge_transfer_delete() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.bridge_group_id IS NOT NULL THEN
   INSERT INTO context_transfer_tombstone(group_id,sync_id,version,snapshot)
   VALUES(OLD.bridge_group_id,OLD.sync_id,OLD.version,to_jsonb(OLD) || jsonb_build_object(
     '_from_group_id',(SELECT group_id FROM account WHERE account_id=OLD.from_account_id),
     '_to_group_id',(SELECT group_id FROM account WHERE account_id=OLD.to_account_id),
     '_from_sync_id',(SELECT sync_id FROM account WHERE account_id=OLD.from_account_id),
     '_to_sync_id',(SELECT sync_id FROM account WHERE account_id=OLD.to_account_id),
     '_from_name',(SELECT name FROM account WHERE account_id=OLD.from_account_id AND group_id IS NOT NULL),
     '_to_name',(SELECT name FROM account WHERE account_id=OLD.to_account_id AND group_id IS NOT NULL)))
   ON CONFLICT(sync_id) DO UPDATE SET version=excluded.version,snapshot=excluded.snapshot,restored=FALSE;
 END IF;
 RETURN OLD;
END;
$$;
CREATE TRIGGER bridge_transfer_delete BEFORE DELETE ON transfer FOR EACH ROW EXECUTE FUNCTION capture_bridge_transfer_delete();
CREATE FUNCTION restore_bridge_context() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE saved context_transfer_tombstone;
BEGIN
 SELECT * INTO saved FROM context_transfer_tombstone WHERE sync_id=NEW.sync_id AND NOT restored;
 IF FOUND THEN
   IF NEW.bridge_group_id IS NOT NULL AND NEW.bridge_group_id<>saved.group_id THEN
     RAISE EXCEPTION 'Transfer context is immutable' USING ERRCODE='23514';
   END IF;
   NEW.bridge_group_id:=saved.group_id;
   NEW.created_by:=(saved.snapshot->>'created_by')::BIGINT;
   NEW.recorded_at:=(saved.snapshot->>'recorded_at')::TIMESTAMPTZ;
 END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER bridge_transfer_restore BEFORE INSERT ON transfer FOR EACH ROW EXECUTE FUNCTION restore_bridge_context();
CREATE FUNCTION finish_bridge_restore() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 UPDATE context_transfer_tombstone SET restored=TRUE WHERE sync_id=NEW.sync_id;
 RETURN NEW;
END;
$$;
CREATE TRIGGER zz_bridge_restore_complete AFTER INSERT ON transfer FOR EACH ROW EXECUTE FUNCTION finish_bridge_restore();
-- Group entries have an online server-recorded creation instant, preserved when moved.
INSERT INTO personal_event_origin(entity_type,sync_id,created_at)
 SELECT 'ENTRY',sync_id,recorded_at FROM entry WHERE group_id IS NOT NULL AND recorded_at IS NOT NULL ON CONFLICT DO NOTHING;
CREATE FUNCTION remember_group_entry_origin() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.group_id IS NOT NULL AND NEW.recorded_at IS NOT NULL THEN
   INSERT INTO personal_event_origin(entity_type,sync_id,created_at) VALUES('ENTRY',NEW.sync_id,NEW.recorded_at) ON CONFLICT DO NOTHING;
 END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER group_entry_origin AFTER INSERT ON entry FOR EACH ROW EXECUTE FUNCTION remember_group_entry_origin();

CREATE OR REPLACE FUNCTION capture_personal_operation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE restored_snapshot JSONB; old_data JSONB; new_data JSONB; row_data JSONB; key UUID; owner_key BIGINT; event_key BIGINT;
 event_context JSONB; supplied_created TIMESTAMPTZ; original_created TIMESTAMPTZ; known_origin BOOLEAN; timed BOOLEAN := FALSE;
 event_time TIMESTAMPTZ; is_sync BOOLEAN := COALESCE(current_setting('app.private_sync',TRUE),'')='true';
BEGIN
 IF TG_OP<>'INSERT' THEN
   IF TG_TABLE_NAME='entry' THEN old_data:=personal_entry_state(OLD); ELSE old_data:=personal_transfer_state(OLD); END IF;
 END IF;
 IF TG_OP<>'DELETE' THEN
   IF TG_TABLE_NAME='entry' THEN new_data:=personal_entry_state(NEW); ELSE new_data:=personal_transfer_state(NEW); END IF;
 END IF;
 row_data:=CASE WHEN TG_OP='DELETE' THEN to_jsonb(OLD) ELSE to_jsonb(NEW) END;
 IF row_data->>'group_id' IS NOT NULL THEN
   IF TG_TABLE_NAME='entry' AND TG_OP='UPDATE' AND to_jsonb(OLD)->>'user_id' IS NOT NULL THEN row_data:=to_jsonb(OLD);
   ELSE RETURN COALESCE(NEW,OLD); END IF;
 END IF;
 key:=(row_data->>'sync_id')::UUID;
 IF TG_TABLE_NAME='entry' THEN owner_key:=(row_data->>'user_id')::BIGINT;
 ELSE SELECT COALESCE(a.user_id,b.user_id) INTO owner_key FROM account a JOIN account b ON b.account_id=(row_data->>'to_account_id')::BIGINT
   WHERE a.account_id=(row_data->>'from_account_id')::BIGINT; END IF;
 IF owner_key IS NULL THEN RETURN COALESCE(NEW,OLD); END IF;
 IF TG_TABLE_NAME='entry' AND TG_OP='INSERT' THEN
   SELECT restore_snapshot INTO restored_snapshot FROM sync_tombstone
     WHERE user_id=owner_key AND entity_type='ENTRY' AND sync_id=key AND NOT restored;
   IF COALESCE((restored_snapshot->>'shared_entry_complete')::BOOLEAN,FALSE) THEN
     old_data:=personal_entry_state(jsonb_populate_record(NULL::entry,restored_snapshot));
   END IF;
 END IF;
 IF TG_TABLE_NAME='transfer' AND TG_OP='INSERT' THEN
   SELECT snapshot INTO restored_snapshot FROM context_transfer_tombstone WHERE sync_id=key AND NOT restored;
   IF FOUND THEN old_data:=personal_transfer_state(jsonb_populate_record(NULL::transfer,restored_snapshot)); END IF;
 END IF;
 IF is_sync AND COALESCE(current_setting('app.personal_event',TRUE),'')<>'' THEN
   event_context:=current_setting('app.personal_event',TRUE)::JSONB;
   timed:=event_context->>'entityType'=upper(TG_TABLE_NAME) AND event_context->>'syncId'=key::TEXT;
 END IF;
 IF timed THEN
   event_time:=(event_context->>'occurredAt')::TIMESTAMPTZ;
   supplied_created:=(event_context->>'createdAt')::TIMESTAMPTZ;
   SELECT created_at INTO original_created FROM personal_event_origin WHERE entity_type=upper(TG_TABLE_NAME) AND sync_id=key FOR UPDATE;
   known_origin:=FOUND;
   IF (event_context->>'creation')::BOOLEAN THEN
     IF supplied_created IS NULL OR supplied_created IS DISTINCT FROM event_time THEN
       RAISE EXCEPTION 'A creation event requires equal createdAt and occurredAt' USING ERRCODE='23514';
     END IF;
     IF known_origin AND original_created IS DISTINCT FROM supplied_created THEN
       RAISE EXCEPTION 'Creation time is immutable; legacy unknown creation times cannot be guessed' USING ERRCODE='23514';
     END IF;
   ELSIF supplied_created IS NOT NULL AND original_created IS DISTINCT FROM supplied_created THEN
     RAISE EXCEPTION 'Creation time is immutable; legacy unknown creation times cannot be guessed' USING ERRCODE='23514';
   END IF;
 ELSIF NOT is_sync THEN event_time:=clock_timestamp(); END IF;
 INSERT INTO personal_event_origin(entity_type,sync_id,created_at)
 VALUES(upper(TG_TABLE_NAME),key,
   CASE WHEN timed AND (event_context->>'creation')::BOOLEAN THEN supplied_created
        WHEN NOT is_sync AND TG_OP='INSERT' THEN event_time ELSE NULL END) ON CONFLICT DO NOTHING;
 INSERT INTO personal_event(entity_type,sync_id,kind,occurred_at,actor_id,before_state,after_state)
 VALUES(upper(TG_TABLE_NAME),key,TG_OP,event_time,COALESCE(NULLIF(current_setting('app.personal_actor',TRUE),'')::BIGINT,(row_data->>'last_edited_by')::BIGINT,owner_key),old_data,new_data) RETURNING id INTO event_key;
 PERFORM publish_personal_event(event_key);
 RETURN COALESCE(NEW,OLD);
END;
$$;

CREATE OR REPLACE VIEW sync_personal_entity AS
SELECT a.user_id, 'ACCOUNT'::VARCHAR(30) AS entity_type, a.sync_id,
    jsonb_build_object(
        'id', a.account_id,
        'syncId', a.sync_id,
        'version', a.version,
        'name', a.name,
        'amount', a.amount,
        'description', a.description,
        'currencyCode', a.currency_code,
        'iconKey', a.icon_key,
        'archivedAt', a.archived_at,
        'shared', EXISTS (
            SELECT 1
            FROM group_account_access g
            WHERE g.account_id = a.account_id
        )
    ) AS payload
FROM account a

UNION ALL

SELECT owners.user_id, 'CATEGORY', c.sync_id,
    jsonb_build_object(
        'id', c.category_id,
        'syncId', c.sync_id,
        'version', c.version,
        'name', c.name,
        'defaultKey', c.default_key,
        'type', c.type,
        'readOnly', c.user_id IS DISTINCT FROM owners.user_id
    )
FROM category c
CROSS JOIN LATERAL (
    SELECT c.user_id WHERE c.user_id IS NOT NULL
    UNION
    SELECT e.user_id
    FROM entry e
    WHERE e.category_id = c.category_id
) AS owners(user_id)

UNION ALL

SELECT e.user_id, 'ENTRY', e.sync_id,
    jsonb_build_object(
        'id', e.id,
        'syncId', e.sync_id,
        'version', e.version,
        'title', e.title,
        'type', e.type,
        'amount', e.amount,
        'dateTime', e.date_time,
        'description', e.description,
        'accountSyncId', a.sync_id,
        'categorySyncId', c.sync_id
    )
FROM entry e
JOIN account a ON a.account_id = e.account_id
JOIN category c ON c.category_id = e.category_id

UNION ALL

SELECT owners.user_id, 'TRANSFER', t.sync_id,
    CASE WHEN t.bridge_group_id IS NULL THEN
    jsonb_build_object(
        'id', t.id,
        'syncId', t.sync_id,
        'version', t.version,
        'amount', t.amount,
        'targetAmount', t.target_amount,
        'sourceCurrencyCode', t.source_currency_code,
        'targetCurrencyCode', t.target_currency_code,
        'dateTime', t.date_time,
        'description', t.description,
        'fromAccountSyncId', f.sync_id,
        'toAccountSyncId', dest.sync_id,
        'fromAccountName', f.name,
        'toAccountName', dest.name,
        'fromAccountOwned', f.user_id = owners.user_id,
        'toAccountOwned', dest.user_id = owners.user_id
    )
    ELSE jsonb_build_object(
        'id',t.id,'syncId',t.sync_id,'version',t.version,'dateTime',t.date_time,'description',t.description,
        'amount',CASE WHEN f.user_id=owners.user_id THEN t.amount ELSE NULL END,
        'targetAmount',CASE WHEN dest.user_id=owners.user_id THEN t.target_amount ELSE NULL END,
        'sourceCurrencyCode',CASE WHEN f.user_id=owners.user_id THEN t.source_currency_code ELSE NULL END,
        'targetCurrencyCode',CASE WHEN dest.user_id=owners.user_id THEN t.target_currency_code ELSE NULL END,
        'fromAccountSyncId',CASE WHEN f.user_id=owners.user_id THEN f.sync_id ELSE NULL END,
        'toAccountSyncId',CASE WHEN dest.user_id=owners.user_id THEN dest.sync_id ELSE NULL END,
        'fromAccountName',CASE WHEN f.user_id=owners.user_id THEN f.name ELSE 'External account' END,
        'toAccountName',CASE WHEN dest.user_id=owners.user_id THEN dest.name ELSE 'External account' END,
        'fromAccountOwned',COALESCE(f.user_id=owners.user_id,FALSE),'toAccountOwned',COALESCE(dest.user_id=owners.user_id,FALSE),
        'readOnly',NOT COALESCE(f.user_id=owners.user_id AND dest.user_id=owners.user_id,FALSE), 'crossBudget',TRUE)
    END
FROM transfer t
JOIN account f ON f.account_id = t.from_account_id
JOIN account dest ON dest.account_id = t.to_account_id
CROSS JOIN LATERAL (
    SELECT f.user_id
    UNION
    SELECT dest.user_id
) AS owners(user_id);
