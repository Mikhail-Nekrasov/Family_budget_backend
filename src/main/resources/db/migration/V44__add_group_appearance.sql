ALTER TABLE budget_group
    ADD COLUMN description VARCHAR(1000) NOT NULL DEFAULT '',
    ADD COLUMN icon_key VARCHAR(64) NOT NULL DEFAULT 'groups',
    ADD COLUMN icon_color VARCHAR(7);
