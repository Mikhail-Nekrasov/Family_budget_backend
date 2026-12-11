CREATE VIEW sync_transfer_participant AS
SELECT t.sync_id,
       participant.user_id,
       jsonb_build_object(
           'groupId', t.bridge_group_id,
           'canEdit', participant.user_id = f.user_id AND t.created_by IS NOT DISTINCT FROM f.user_id,
           'source', jsonb_build_object('id', f.account_id, 'syncId', f.sync_id, 'name', f.name,
               'owner', fu.username, 'icon', f.icon_key, 'color', fp.settings ->> ('account:' || f.sync_id || ':color'),
               'currency', t.source_currency_code, 'amount', t.amount),
           'target', jsonb_build_object('id', dest.account_id, 'syncId', dest.sync_id, 'name', dest.name,
               'owner', tu.username, 'icon', dest.icon_key, 'color', tp.settings ->> ('account:' || dest.sync_id || ':color'),
               'currency', t.target_currency_code, 'amount', t.target_amount)
       ) AS details
FROM transfer t
JOIN account f ON f.account_id = t.from_account_id
JOIN account dest ON dest.account_id = t.to_account_id
JOIN users fu ON fu.id = f.user_id
JOIN users tu ON tu.id = dest.user_id
LEFT JOIN budget_preferences fp ON fp.user_id = f.user_id
LEFT JOIN budget_preferences tp ON tp.user_id = dest.user_id
CROSS JOIN LATERAL (VALUES (f.user_id), (dest.user_id)) participant(user_id)
WHERE t.bridge_group_id IS NOT NULL AND f.user_id <> dest.user_id;

INSERT INTO sync_change(user_id, entity_type, sync_id)
SELECT user_id, 'TRANSFER', sync_id FROM sync_transfer_participant;
