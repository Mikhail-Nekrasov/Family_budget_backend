-- Journal only fields disclosed for this share, never the raw personal event.
CREATE FUNCTION disclosed_financial_audit_state(
    operation group_disclosed_operation, share personal_share
) RETURNS JSONB LANGUAGE plpgsql STABLE AS $$
DECLARE
    state JSONB := operation.data;
    outgoing BOOLEAN;
BEGIN
    IF state IS NULL THEN RETURN NULL; END IF;
    IF operation.entity_type = 'TRANSFER' THEN
        outgoing := state->>'fromAccountSyncId' = share.account_sync_id::TEXT;
        state := jsonb_build_object(
            'id', state->'id', 'syncId', state->'syncId', 'type', 'TRANSFER',
            'dateTime', state->'dateTime', 'description', state->'description',
            'createdByUserId', state->'createdByUserId', 'recordedAt', state->'recordedAt',
            'direction', CASE WHEN outgoing THEN 'OUTGOING' ELSE 'INCOMING' END,
            'amount', CASE WHEN outgoing THEN state->'amount' ELSE state->'targetAmount' END,
            'currencyCode', CASE WHEN outgoing THEN state->'sourceCurrencyCode' ELSE state->'targetCurrencyCode' END
        );
    ELSIF state->>'categoryDefaultKey' IS NOT NULL THEN
        -- A private rename and identifiers of a personal default are not group data.
        state := state - 'categoryId' - 'categorySyncId' - 'categoryName' - 'categoryOwnerUsername';
    END IF;
    RETURN state || jsonb_build_object(
        'shareId', share.id, 'accountSyncId', share.account_sync_id, 'deleted', operation.deleted
    );
END;
$$;

CREATE OR REPLACE FUNCTION publish_personal_event(event_key BIGINT) RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE
    event personal_event;
    share personal_share;
    previous group_disclosed_operation;
    current_state group_disclosed_operation;
    before_json JSONB;
    after_json JSONB;
    actor_key BIGINT;
    actor_name TEXT;
    event_context JSONB;
    journal_action TEXT;
BEGIN
    SELECT * INTO event FROM personal_event WHERE id = event_key;
    IF event.occurred_at IS NULL THEN RETURN; END IF;
    actor_key := event.actor_id;
    IF NULLIF(current_setting('app.personal_event', TRUE), '') IS NOT NULL THEN
        event_context := current_setting('app.personal_event', TRUE)::JSONB;
        IF event_context->>'entityType' = event.entity_type AND event_context->>'syncId' = event.sync_id::TEXT THEN
            actor_key := COALESCE((event_context->>'actorId')::BIGINT, actor_key);
        END IF;
    ELSIF event.kind = 'DELETE' AND event.entity_type = 'ENTRY' THEN
        -- A personal deletion is by the owner, even if a member last edited the entry.
        SELECT COALESCE(a.user_id, actor_key) INTO actor_key FROM account a
        WHERE a.sync_id = (event.before_state->>'accountSyncId')::UUID;
    END IF;
    SELECT username INTO actor_name FROM users WHERE id = actor_key;

    FOR share IN SELECT p.* FROM personal_share p
        WHERE personal_state_references(event.before_state, p.account_sync_id)
           OR personal_state_references(event.after_state, p.account_sync_id)
           OR EXISTS (
               SELECT 1 FROM group_disclosed_operation d
               WHERE d.share_id = p.id AND d.entity_type = event.entity_type AND d.sync_id = event.sync_id
           )
        ORDER BY p.id FOR UPDATE OF p
    LOOP
        SELECT * INTO previous FROM group_disclosed_operation
        WHERE share_id = share.id AND entity_type = event.entity_type AND sync_id = event.sync_id;
        PERFORM rebuild_disclosed_operation(share.id, event.entity_type, event.sync_id);
        SELECT * INTO current_state FROM group_disclosed_operation
        WHERE share_id = share.id AND entity_type = event.entity_type AND sync_id = event.sync_id;

        -- Group commands already write their own audit events. Also ignore replayed,
        -- excluded or superseded source events and events without a visible change.
        IF NULLIF(current_setting('app.personal_actor', TRUE), '') IS NOT NULL
            OR actor_name IS NULL OR current_state.last_event_id IS DISTINCT FROM event.id
            OR previous.last_event_id IS NOT DISTINCT FROM current_state.last_event_id THEN
            CONTINUE;
        END IF;
        before_json := disclosed_financial_audit_state(previous, share);
        after_json := disclosed_financial_audit_state(current_state, share);
        IF (before_json - 'version' - 'lastEditedByUserId') IS NOT DISTINCT FROM
           (after_json - 'version' - 'lastEditedByUserId') THEN
            CONTINUE;
        END IF;

        journal_action := 'DISCLOSED_' || event.entity_type || CASE
            WHEN current_state.deleted THEN '_DELETE'
            WHEN previous.deleted THEN '_RESTORE'
            WHEN previous.last_event_id IS NULL THEN '_CREATE'
            ELSE '_UPDATE'
        END;
        INSERT INTO group_audit_event(
            group_id, actor_id, actor_username, occurred_at, action, entity_id, entity_sync_id,
            account_id, before_state, after_state, financial
        ) VALUES (
            share.group_id, actor_key, actor_name, event.occurred_at, journal_action,
            (current_state.data->>'id')::BIGINT, event.sync_id,
            NULL, before_json::TEXT, after_json::TEXT, TRUE
        );
    END LOOP;
END;
$$;
