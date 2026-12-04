ALTER TABLE account ADD COLUMN group_color VARCHAR(7);
ALTER TABLE account ADD CONSTRAINT chk_account_group_color CHECK (
    group_color IS NULL OR (group_id IS NOT NULL AND group_color ~ '^#[0-9A-F]{6}$')
);
ALTER TABLE category ADD COLUMN group_color VARCHAR(7);
ALTER TABLE category ADD COLUMN group_icon_key VARCHAR(64);
ALTER TABLE category ADD COLUMN group_name_overrides TEXT;
UPDATE category SET group_name_overrides = '{}' WHERE group_id IS NOT NULL;
CREATE FUNCTION initialize_group_category_names() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.group_id IS NOT NULL AND NEW.group_name_overrides IS NULL THEN NEW.group_name_overrides := '{}'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER category_group_names BEFORE INSERT ON category
    FOR EACH ROW EXECUTE FUNCTION initialize_group_category_names();
ALTER TABLE category ADD CONSTRAINT chk_category_group_metadata CHECK (
    (group_id IS NULL AND group_color IS NULL AND group_icon_key IS NULL AND group_name_overrides IS NULL) OR
    (group_id IS NOT NULL AND group_name_overrides IS NOT NULL AND jsonb_typeof(group_name_overrides::jsonb) = 'object'
        AND (group_color IS NULL OR group_color ~ '^#[0-9A-F]{6}$')
        AND (group_icon_key IS NULL OR group_icon_key ~ '^[A-Za-z0-9_-]{1,64}$'))
);

ALTER TABLE group_audit_event ADD COLUMN financial BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE group_audit_event ALTER COLUMN account_id DROP NOT NULL;
ALTER TABLE group_audit_event DROP CONSTRAINT group_audit_event_group_id_fkey;
ALTER TABLE group_audit_event ADD CONSTRAINT group_audit_event_group_id_fkey
    FOREIGN KEY (group_id) REFERENCES budget_group(id) ON DELETE CASCADE;
CREATE INDEX idx_group_audit_kind ON group_audit_event(group_id, financial, id DESC);
CREATE OR REPLACE FUNCTION protect_group_audit_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' AND NOT EXISTS (SELECT 1 FROM budget_group WHERE id = OLD.group_id) THEN RETURN OLD; END IF;
    RAISE EXCEPTION 'Group history is append-only' USING ERRCODE = '23514';
END;
$$;
CREATE FUNCTION protect_group_with_financial_history() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM group_audit_event WHERE group_id = OLD.id AND financial) THEN
        RAISE EXCEPTION 'A group with financial history cannot be deleted' USING ERRCODE = '23514';
    END IF;
    RETURN OLD;
END;
$$;
CREATE TRIGGER group_preserve_financial_history BEFORE DELETE ON budget_group
    FOR EACH ROW EXECUTE FUNCTION protect_group_with_financial_history();
