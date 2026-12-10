-- Preserve operations disclosed before date-based eligibility was introduced.
ALTER TABLE group_disclosed_operation ADD COLUMN legacy_disclosed_through BIGINT;
UPDATE group_disclosed_operation SET legacy_disclosed_through = last_event_id;

-- Operation dates are stored as wall-clock timestamps without an offset.
-- Use the server's UTC convention consistently when comparing to sharing instants.
CREATE FUNCTION personal_share_covers_instant(share_key BIGINT, operation_date TIMESTAMPTZ)
RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
 SELECT EXISTS (
   SELECT 1 FROM personal_share_period p WHERE p.share_id=share_key
   AND operation_date >= p.opened_at
   AND (p.closed_at IS NULL OR operation_date < p.closed_at)
 )
$$;

ALTER TABLE personal_event ADD COLUMN operation_instant TIMESTAMPTZ;
CREATE FUNCTION capture_personal_operation_instant() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 NEW.operation_instant := NULLIF(current_setting('app.operation_instant', TRUE), '')::TIMESTAMPTZ;
 RETURN NEW;
END;
$$;
CREATE TRIGGER personal_event_capture_operation_instant BEFORE INSERT ON personal_event
FOR EACH ROW EXECUTE FUNCTION capture_personal_operation_instant();

CREATE OR REPLACE FUNCTION rebuild_disclosed_operation(target_share BIGINT, target_type TEXT, target_sync UUID) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE
 s personal_share;
 e personal_event;
 seed RECORD;
 created TIMESTAMPTZ;
 candidate JSONB;
 published JSONB;
 was_published BOOLEAN := FALSE;
 is_deleted BOOLEAN := FALSE;
 anchor BIGINT := 0;
 latest BIGINT := 0;
 allowed BOOLEAN;
 legacy_through BIGINT;
BEGIN
 SELECT * INTO s FROM personal_share WHERE id=target_share FOR UPDATE;
 IF NOT FOUND THEN RETURN; END IF;
 SELECT legacy_disclosed_through INTO legacy_through FROM group_disclosed_operation
 WHERE share_id=s.id AND entity_type=target_type AND sync_id=target_sync;
 SELECT created_at INTO created FROM personal_event_origin WHERE entity_type=target_type AND sync_id=target_sync;
 SELECT z.* INTO seed FROM personal_share_seed z JOIN personal_share_period p ON p.id=z.period_id
 WHERE p.share_id=s.id AND z.entity_type=target_type AND z.sync_id=target_sync ORDER BY p.id DESC LIMIT 1;
 IF FOUND THEN candidate:=seed.data; published:=seed.data; is_deleted:=seed.deleted;
   was_published:=TRUE; anchor:=seed.anchor_event_id; latest:=anchor;
 END IF;
 allowed:=was_published OR EXISTS(SELECT 1 FROM personal_share_period p WHERE p.share_id=s.id
   AND created>=p.opened_at AND (p.closed_at IS NULL OR created<p.closed_at));
 IF NOT allowed THEN RETURN; END IF;
 FOR e IN SELECT * FROM personal_event WHERE entity_type=target_type AND sync_id=target_sync AND id>anchor ORDER BY id LOOP
   IF e.occurred_at IS NULL OR NOT EXISTS(SELECT 1 FROM personal_share_period p WHERE p.share_id=s.id
      AND e.occurred_at>=p.opened_at AND (p.closed_at IS NULL OR e.occurred_at<p.closed_at)) THEN CONTINUE; END IF;
   IF e.after_state IS NOT NULL THEN
     IF candidate IS NULL THEN candidate:=e.after_state;
     ELSE candidate:=candidate || personal_state_delta(e.before_state,e.after_state); END IF;
     IF personal_state_references(e.after_state,s.account_sync_id) THEN
       -- Already disclosed rows and explicit history seeds retain their visibility.
       IF target_type = 'ENTRY' AND NOT was_published AND e.id > COALESCE(legacy_through, 0)
          AND NOT personal_share_covers_instant(s.id, COALESCE(e.operation_instant, (candidate->>'dateTime')::TIMESTAMP AT TIME ZONE 'UTC'))
       THEN CONTINUE; END IF;
       published:=candidate; is_deleted:=FALSE; was_published:=TRUE; latest:=e.id;
     ELSIF was_published AND personal_state_references(e.before_state,s.account_sync_id) THEN
       is_deleted:=TRUE; latest:=e.id;
     END IF;
   ELSIF was_published AND personal_state_references(e.before_state,s.account_sync_id) THEN
     is_deleted:=TRUE; latest:=e.id;
   END IF;
 END LOOP;
 IF was_published THEN
   INSERT INTO group_disclosed_operation(share_id,entity_type,sync_id,data,deleted,last_event_id)
   VALUES(s.id,target_type,target_sync,published,is_deleted,latest)
   ON CONFLICT(share_id,entity_type,sync_id) DO UPDATE SET data=excluded.data,deleted=excluded.deleted,last_event_id=excluded.last_event_id;
 END IF;
END;
$$;
-- A confirmed move explicitly discloses the resulting entry to the selected group.
CREATE FUNCTION disclose_moved_personal_entry(share_key BIGINT, entry_sync UUID)
RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE period_key BIGINT; event personal_event;
BEGIN
 SELECT id INTO STRICT period_key FROM personal_share_period
 WHERE share_id=share_key AND closed_at IS NULL;
 SELECT * INTO STRICT event FROM personal_event WHERE entity_type='ENTRY' AND sync_id=entry_sync
 ORDER BY id DESC LIMIT 1;
 INSERT INTO personal_share_seed(period_id,entity_type,sync_id,anchor_event_id,data,deleted)
 VALUES(period_key,'ENTRY',entry_sync,event.id,event.after_state,FALSE)
 ON CONFLICT(period_id,entity_type,sync_id) DO UPDATE SET
   anchor_event_id=excluded.anchor_event_id, data=excluded.data, deleted=FALSE;
 PERFORM rebuild_disclosed_operation(share_key,'ENTRY',entry_sync);
END;
$$;
