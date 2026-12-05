ALTER TABLE group_membership ADD COLUMN selected_in_summary BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE group_membership SET selected_in_summary = TRUE WHERE show_in_personal_budget = TRUE;
