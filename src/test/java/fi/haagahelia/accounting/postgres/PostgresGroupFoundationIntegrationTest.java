package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.service.*;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
@Transactional
class PostgresGroupFoundationIntegrationTest {
    @Autowired private UserRepository users;
    @Autowired private BudgetGroupRepository groups;
    @Autowired private AccountRepository accounts;
    @Autowired private CategoryRepository categories;
    @Autowired private GroupMembershipRepository memberships;
    @Autowired private GroupService groupService;
    @Autowired private CategoryService categoryService;
    @Autowired private AccountAccessService accountAccess;
    @Autowired private JdbcTemplate jdbc;

    private User owner;
    private BudgetGroup group;

    @BeforeEach
    void setUp() {
        owner = new User();
        owner.setUsername("group_foundation_owner");
        owner.setPassword("unused");
        owner.setRoles(Set.of());
        users.saveAndFlush(owner);
        group = groups.findById(groupService.createGroup("Family", owner).id()).orElseThrow();
        categories.flush();
    }

    @Test
    void eachGroupGetsIndependentDefaultsWithoutAddingPersonalCategories() {
        var other = groupService.createGroup("Trip", owner);
        categories.flush();
        var first = categories.findGroupCategories(group.getId());
        var second = categories.findGroupCategories(other.id());
        assertEquals(DefaultCategoryTemplates.ALL.size(), first.size());
        assertEquals(first.size(), second.size());
        assertTrue(categories.findByUser(owner).isEmpty());
        for (var category : first) {
            assertNull(category.getUser());
            assertFalse(category.isGlobal());
            assertTrue(second.stream().noneMatch(c -> c.getSyncId().equals(category.getSyncId())));
        }
        first.get(0).setName("Changed only in Family");
        categories.flush();
        assertTrue(second.stream().noneMatch(c -> c.getName().equals("Changed only in Family")));
    }

    @Test
    void groupAccountDoesNotLeakIntoPersonalQueriesOrSync() {
        var personal = accounts.saveAndFlush(new Account("Mine", new BigDecimal("20"), "", owner));
        var shared = accounts.saveAndFlush(Account.forGroup("Family cash", new BigDecimal("30"), "", group));
        assertEquals(Set.of(personal.getSyncId()), accounts.findByUser(owner).stream()
            .map(account -> java.util.Objects.requireNonNull(account).getSyncId()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(shared.getSyncId(), accounts.findGroupAccounts(group.getId()).get(0).getSyncId());
        assertEquals(0, jdbc.queryForObject("""
            SELECT count(*) FROM sync_personal_entity
            WHERE user_id = ? AND sync_id = ?
            """, Integer.class, owner.getId(), shared.getSyncId()));
        // Group writes remain closed until the dedicated permission-aware API is introduced.
        assertFalse(accountAccess.canRead(shared, owner));
        assertFalse(accountAccess.canEdit(shared, owner));
    }

    @Test
    void privateCategoryDeletionCannotDeleteAGroupCategoryEvenForGroupOwner() {
        var category = categories.findGroupCategories(group.getId()).get(0);
        var error = assertThrows(ResponseStatusException.class,
            () -> categoryService.deleteCategory(category.getCategory_id(), owner));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
    }

    @Test
    void databaseRejectsAccountWithBothOwners() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
            INSERT INTO account(name, amount, user_id, group_id) VALUES ('Invalid', 0, ?, ?)
            """, owner.getId(), group.getId()));
    }

    @Test
    void databaseRejectsAccountWithNoOwner() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "INSERT INTO account(name, amount) VALUES ('Invalid', 0)"));
    }

    @Test
    void databaseRejectsCategoryWithBothOwners() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
            INSERT INTO category(name, type, user_id, group_id) VALUES ('Invalid', 'EXPENSE', ?, ?)
            """, owner.getId(), group.getId()));
    }

    @Test
    void duplicateDefaultKeyInOneGroupIsRejected() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
            INSERT INTO category(name, type, group_id, default_key)
            VALUES ('Duplicate food', 'EXPENSE', ?, 'groceries')
            """, group.getId()));
    }

    @Test
    void membershipRolesPersistWithoutDuplicatingGroupOwnership() {
        var membership = memberships.findByGroup_IdOrderByJoinedAtAscIdAsc(group.getId()).get(0);
        assertEquals(GroupMemberRole.MEMBER, membership.getRole());
        membership.setRole(GroupMemberRole.ADMIN);
        memberships.flush();
        assertEquals("ADMIN", jdbc.queryForObject(
            "SELECT member_role FROM group_membership WHERE id = ?", String.class, membership.getId()));
        assertEquals(owner.getId(), group.getOwner().getId());
    }

    @Test
    void emptyGroupCanStillBeDeletedWithItsUnusedDefaultCategories() {
        Long id = group.getId();
        groupService.deleteGroup(id, owner);
        assertFalse(groups.existsById(id));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM category WHERE group_id = ?", Integer.class, id));
        assertTrue(users.existsById(owner.getId()));
    }
}
