-- Only the owner's signed leg. No membership, peer account or permission is created.
CREATE TABLE backup_transfer_history (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL REFERENCES account(account_id),
    sync_id UUID NOT NULL,
    delta NUMERIC NOT NULL CHECK (delta <> 0),
    occurred_at TIMESTAMPTZ NOT NULL,
    description TEXT,
    UNIQUE (user_id, sync_id)
);
CREATE INDEX backup_history_account ON backup_transfer_history(account_id);

ALTER VIEW sync_personal_entity RENAME TO sync_live_personal_entity;
CREATE VIEW sync_personal_entity AS
SELECT * FROM sync_live_personal_entity
UNION ALL
SELECT h.user_id, 'TRANSFER', h.sync_id,
    jsonb_build_object('id', h.id, 'version', 0, 'syncId', h.sync_id,
      'dateTime', h.occurred_at AT TIME ZONE 'UTC', 'historyInstant', h.occurred_at,
      'description', h.description, 'crossBudget', TRUE, 'readOnly', TRUE,
      'fromAccountOwned', h.delta < 0, 'toAccountOwned', h.delta > 0,
      'fromAccountSyncId', CASE WHEN h.delta < 0 THEN a.sync_id END,
      'toAccountSyncId', CASE WHEN h.delta > 0 THEN a.sync_id END,
      'amount', abs(h.delta), 'targetAmount', abs(h.delta),
      'sourceCurrencyCode', a.currency_code, 'targetCurrencyCode', a.currency_code)
FROM backup_transfer_history h
JOIN account a ON a.account_id=h.account_id AND a.user_id=h.user_id;
