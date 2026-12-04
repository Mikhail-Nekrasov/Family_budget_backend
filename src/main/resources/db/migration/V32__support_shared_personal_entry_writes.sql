-- Full personal source snapshots are private restore data, never a group response.
CREATE OR REPLACE FUNCTION capture_deleted_financial_version() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE snapshot JSONB := to_jsonb(OLD); owner_key BIGINT;
BEGIN
 IF snapshot->>'group_id' IS NOT NULL THEN RETURN OLD; END IF;
 SELECT user_id INTO owner_key FROM account WHERE account_id=COALESCE((snapshot->>'account_id')::BIGINT,(snapshot->>'from_account_id')::BIGINT);
 UPDATE sync_tombstone SET restore_snapshot=CASE WHEN TG_TABLE_NAME='entry'
   THEN snapshot || jsonb_build_object('shared_entry_complete',TRUE)
   ELSE jsonb_strip_nulls(jsonb_build_object('version',snapshot->'version','type',snapshot->'type',
        'created_by',snapshot->'created_by','recorded_at',snapshot->'recorded_at')) END
 WHERE entity_type=upper(TG_TABLE_NAME) AND sync_id=OLD.sync_id AND user_id=owner_key AND NOT restored;
 RETURN OLD;
END;
$$;

-- Group-context deletions retain the acting participant without a fake edit/version bump.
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
 IF row_data->>'group_id' IS NOT NULL THEN RETURN COALESCE(NEW,OLD); END IF;
 key:=(row_data->>'sync_id')::UUID;
 IF TG_TABLE_NAME='entry' THEN owner_key:=(row_data->>'user_id')::BIGINT;
 ELSE SELECT user_id INTO owner_key FROM account WHERE account_id=(row_data->>'from_account_id')::BIGINT; END IF;
 IF owner_key IS NULL THEN RETURN COALESCE(NEW,OLD); END IF;
 IF TG_TABLE_NAME='entry' AND TG_OP='INSERT' THEN
   SELECT restore_snapshot INTO restored_snapshot FROM sync_tombstone
     WHERE user_id=owner_key AND entity_type='ENTRY' AND sync_id=key AND NOT restored;
   IF COALESCE((restored_snapshot->>'shared_entry_complete')::BOOLEAN,FALSE) THEN
     old_data:=personal_entry_state(jsonb_populate_record(NULL::entry,restored_snapshot));
   END IF;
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
