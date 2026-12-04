package fi.haagahelia.accounting.model;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.HashSet;

import org.junit.jupiter.api.Test;

class GroupOwnershipTest {
    private final User owner = new User();
    private final BudgetGroup group = new BudgetGroup("Family", owner);

    @Test
    void groupAccountDoesNotBelongToItsGroupsOwner() {
        Account account = Account.forGroup("Shared cash", BigDecimal.TEN, "", group);
        assertSame(group, account.getGroup());
        assertTrue(account.isGroupOwned());
        assertNull(account.getUser());
        assertThrows(IllegalStateException.class, () -> account.setUser(owner));
    }

    @Test
    void personalAccountRemainsPersonal() {
        Account account = new Account("Personal cash", BigDecimal.TEN, "", owner);
        assertSame(owner, account.getUser());
        assertNull(account.getGroup());
        assertFalse(account.isGroupOwned());
    }

    @Test
    void groupCategoriesAreNotGlobalOrPersonal() {
        Category category = Category.forGroup("Food", EntryType.EXPENSE, group, "groceries");
        assertSame(group, category.getGroup());
        assertNull(category.getUser());
        assertFalse(category.isGlobal());
        assertEquals("groceries", category.getDefaultKey());
        assertThrows(IllegalStateException.class, () -> category.setUser(owner));
        assertTrue(new Category("Legacy template", EntryType.EXPENSE, null).isGlobal());
    }

    @Test
    void groupFactoriesRequireAGroup() {
        assertThrows(IllegalArgumentException.class,
            () -> Account.forGroup("Cash", BigDecimal.ZERO, "", null));
        assertThrows(IllegalArgumentException.class,
            () -> Category.forGroup("Food", EntryType.EXPENSE, null, null));
    }

    @Test
    void membershipDefaultsToMemberAndOwnershipHasOneSourceOfTruth() {
        GroupMembership membership = new GroupMembership(group, owner);
        assertEquals(GroupMemberRole.MEMBER, membership.getRole());
        assertSame(owner, group.getOwner());
        membership.setRole(GroupMemberRole.ADMIN);
        assertEquals(GroupMemberRole.ADMIN, membership.getRole());
        assertSame(owner, group.getOwner());
        assertThrows(IllegalArgumentException.class, () -> membership.setRole(null));
    }

    @Test
    void defaultTemplateKeysAreUniqueAndCoverBothOperationTypes() {
        var keys = new HashSet<String>();
        for (var template : DefaultCategoryTemplates.ALL) {
            assertTrue(keys.add(template.key()), template.key());
            assertFalse(template.name().isBlank());
        }
        assertTrue(DefaultCategoryTemplates.ALL.stream().anyMatch(t -> t.type() == EntryType.INCOME));
        assertTrue(DefaultCategoryTemplates.ALL.stream().anyMatch(t -> t.type() == EntryType.EXPENSE));
    }
}
