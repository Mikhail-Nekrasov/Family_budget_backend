ALTER TABLE budget_group
    ADD COLUMN archived_at TIMESTAMPTZ,
    ADD COLUMN ownership_offer_id UUID,
    ADD COLUMN ownership_recipient_id BIGINT REFERENCES users(id),
    ADD CONSTRAINT ck_group_ownership_offer CHECK (
        (ownership_offer_id IS NULL AND ownership_recipient_id IS NULL)
        OR (ownership_offer_id IS NOT NULL AND ownership_recipient_id IS NOT NULL
            AND ownership_recipient_id <> owner_id AND archived_at IS NULL)
    );
