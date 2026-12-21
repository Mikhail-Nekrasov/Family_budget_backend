ALTER TABLE personal_share ADD COLUMN retained_color text;
CREATE TABLE erased_account_ref (sync_id uuid PRIMARY KEY);
INSERT INTO erased_account_ref
SELECT DISTINCT s.account_sync_id FROM personal_share s JOIN users u ON u.id=s.owner_id
WHERE u.password='!' AND u.username LIKE 'Deleted-%';
INSERT INTO erased_account_ref
SELECT a.sync_id FROM account a JOIN users u ON u.id=a.user_id
WHERE u.password='!' AND u.username LIKE 'Deleted-%' ON CONFLICT DO NOTHING;
