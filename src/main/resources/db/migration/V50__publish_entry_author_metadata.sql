-- Existing devices receive author metadata in their next incremental download.
INSERT INTO sync_change(user_id, entity_type, sync_id)
SELECT user_id, 'ENTRY', sync_id FROM entry
WHERE user_id IS NOT NULL AND created_by IS NOT NULL AND created_by <> user_id;
