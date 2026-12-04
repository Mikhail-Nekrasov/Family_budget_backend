-- Foundation only: group financial writes are introduced by a later API stage.
ALTER TABLE budget_group ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE group_membership
    ADD COLUMN member_role VARCHAR(16) NOT NULL DEFAULT 'MEMBER',
    ADD CONSTRAINT ck_group_membership_role CHECK (member_role IN ('MEMBER', 'ADMIN'));
-- The owner is still budget_group.owner_id; do not duplicate ownership in member_role.

ALTER TABLE account
    ALTER COLUMN user_id DROP NOT NULL,
    ADD COLUMN group_id BIGINT REFERENCES budget_group(id),
    ADD CONSTRAINT ck_account_owner_scope CHECK (
        (user_id IS NOT NULL AND group_id IS NULL)
        OR (user_id IS NULL AND group_id IS NOT NULL)
    );
CREATE INDEX idx_account_group ON account(group_id) WHERE group_id IS NOT NULL;

ALTER TABLE category
    ADD COLUMN group_id BIGINT REFERENCES budget_group(id) ON DELETE CASCADE,
    ADD CONSTRAINT ck_category_owner_scope CHECK (user_id IS NULL OR group_id IS NULL);
-- Legacy global templates have neither owner. Group categories are not global templates.
CREATE INDEX idx_category_group ON category(group_id) WHERE group_id IS NOT NULL;
CREATE UNIQUE INDEX uq_category_group_default_key
    ON category(group_id, default_key)
    WHERE group_id IS NOT NULL AND default_key IS NOT NULL;

-- Give existing groups independent defaults without changing personal/global categories.
INSERT INTO category(name, type, group_id, default_key)
SELECT template.name, template.type, g.id, template.default_key
FROM budget_group g
CROSS JOIN (VALUES
        ('groceries', 'Groceries', 'EXPENSE'),
        ('transport', 'Transport', 'EXPENSE'),
        ('clothing', 'Clothing', 'EXPENSE'),
        ('rent', 'Rent', 'EXPENSE'),
        ('utilities', 'Utilities', 'EXPENSE'),
        ('restaurants', 'Restaurants', 'EXPENSE'),
        ('gifts', 'Gifts', 'EXPENSE'),
        ('telecom', 'Telecom', 'EXPENSE'),
        ('bankFees', 'Bank fees', 'EXPENSE'),
        ('subscriptions', 'Subscriptions', 'EXPENSE'),
        ('household', 'Household', 'EXPENSE'),
        ('cosmetics', 'Cosmetics', 'EXPENSE'),
        ('health', 'Health', 'EXPENSE'),
        ('sports', 'Sports', 'EXPENSE'),
        ('taxes', 'Taxes', 'EXPENSE'),
        ('insurance', 'Insurance', 'EXPENSE'),
        ('car', 'Car', 'EXPENSE'),
        ('entertainment', 'Entertainment', 'EXPENSE'),
        ('hobbies', 'Hobbies', 'EXPENSE'),
        ('kitchenware', 'Kitchenware', 'EXPENSE'),
        ('furniture', 'Furniture', 'EXPENSE'),
        ('education', 'Education', 'EXPENSE'),
        ('electronics', 'Electronics', 'EXPENSE'),
        ('appliances', 'Appliances', 'EXPENSE'),
        ('family', 'Family', 'EXPENSE'),
        ('videoGames', 'Video games', 'EXPENSE'),
        ('travel', 'Travel', 'EXPENSE'),
        ('pets', 'Pets', 'EXPENSE'),
        ('repairs', 'Repairs', 'EXPENSE'),
        ('charity', 'Charity', 'EXPENSE'),
        ('otherExpense', 'Other', 'EXPENSE'),
        ('salary', 'Salary', 'INCOME'),
        ('interest', 'Interest', 'INCOME'),
        ('rentalIncome', 'Rental income', 'INCOME'),
        ('giftsIncome', 'Gifts', 'INCOME'),
        ('business', 'Self-employment', 'INCOME'),
        ('benefits', 'Benefits', 'INCOME'),
        ('otherIncome', 'Other', 'INCOME')
) AS template(default_key, name, type)
WHERE NOT EXISTS (
    SELECT 1 FROM category existing
    WHERE existing.group_id = g.id AND existing.default_key = template.default_key
);
