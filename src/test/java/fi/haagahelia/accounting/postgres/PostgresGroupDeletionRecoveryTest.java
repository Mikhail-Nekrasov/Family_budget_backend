package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresGroupDeletionRecoveryTest {
    @Autowired private GroupFinanceService finance;
    @Autowired private GroupMetadataService metadata;
    @Autowired private GroupService groups;
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private UserRepository users;
    @Autowired private BudgetGroupRepository groupRepository;
    @Autowired private AccountRepository accounts;
    @Autowired private CategoryRepository categories;
    @Autowired private GroupMembershipRepository memberships;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    @MockitoSpyBean private GroupAuditEventRepository journal;
    private User owner;
    private User member;
    private Long groupId;
    private Long cash;
    private Long yen;
    private Long expense;
    private Long income;
    private static final LocalDateTime DATE = LocalDateTime.of(2026, 12, 3, 10, 0);

    @BeforeEach
    void fixture() {
        transactions.executeWithoutResult(status -> {
            String suffix = UUID.randomUUID().toString();
            owner = user("recovery_owner_" + suffix); member = user("recovery_member_" + suffix);
            groupId = groups.createGroup("Recovery", owner).id();
            BudgetGroup group = groupRepository.findById(groupId).orElseThrow();
            memberships.saveAndFlush(new GroupMembership(group, member));
            Account a = Account.forGroup("Cash", new BigDecimal("100"), "Saved account description", group);
            a.setIconKey("bank"); cash = accounts.saveAndFlush(a).getAccount_id();
            Account b = Account.forGroup("Yen", new BigDecimal("5000"), "", group); b.setCurrencyCode("JPY");
            yen = accounts.saveAndFlush(b).getAccount_id();
            var catalog = categories.findGroupCategories(groupId);
            expense = catalog.stream().filter(c -> c.getType() == EntryType.EXPENSE).findFirst().orElseThrow().getCategory_id();
            income = catalog.stream().filter(c -> c.getType() == EntryType.INCOME).findFirst().orElseThrow().getCategory_id();
            permissions.setPermissions(groupId, cash, owner.getId(), true, true, owner);
            permissions.setPermissions(groupId, yen, owner.getId(), true, true, owner);
        });
    }
    private User user(String username) {
        User user = new User(); user.setUsername(username); user.setPassword("unused"); user.setRoles(Set.of()); return users.saveAndFlush(user);
    }
    private EntryWrite entry(UUID syncId, Long version, String amount, EntryType type) {
        return new EntryWrite(syncId, version, "Operation", type, new BigDecimal(amount), DATE, "Note", cash, type == EntryType.EXPENSE ? expense : income);
    }
    private TransferWrite transfer(UUID syncId, Long version, String amount, String target) {
        return new TransferWrite(syncId, version, cash, yen, new BigDecimal(amount), new BigDecimal(target), DATE, "Transfer");
    }
    private JsonNode tree(CompletedCommand command) { return json.readTree(command.responseBody()); }
    private long id(JsonNode state) { return state.path("operation").path("id").longValue(); }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE group_id=?" + (table.equals("group_audit_event") ? " AND financial" : ""), Long.class, groupId); }
    private long version(Long account) { return jdbc.queryForObject("SELECT version FROM account WHERE account_id=?", Long.class, account); }
    private void balance(Long account, String expected) {
        assertEquals(0, new BigDecimal(expected).compareTo(jdbc.queryForObject("SELECT amount FROM account WHERE account_id=?", BigDecimal.class, account)));
    }
    private JsonNode createEntry(EntryType type) { return tree(finance.createEntry(groupId, UUID.randomUUID(), entry(UUID.randomUUID(), null, "10", type), member)); }
    private JsonNode createTransfer() { return tree(finance.createTransfer(groupId, UUID.randomUUID(), transfer(UUID.randomUUID(), null, "20", "3000"), member)); }
    private void deleteEntry(long id, long version) { finance.deleteEntry(groupId, id, UUID.randomUUID(), new DeleteWrite(version), owner); }
    private void deleteTransfer(long id, long version) { finance.deleteTransfer(groupId, id, UUID.randomUUID(), new DeleteWrite(version), owner); }
    private void deleteAccount(Long account) { finance.deleteAccount(groupId, account, UUID.randomUUID(), new DeleteWrite(version(account)), owner); }
    private long restoredFlag(String type, long id) { return jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity WHERE group_id=? AND entity_type=? AND entity_id=? AND restored", Long.class, groupId, type, id); }

    @ParameterizedTest
    @EnumSource(EntryType.class)
    void deletedIncomeAndExpenseAreRestoredWithOriginalIdentityAndAuthor(EntryType type) {
        JsonNode original = createEntry(type); long id = id(original); deleteEntry(id, 0);
        balance(cash, "100");
        UUID command = UUID.randomUUID(); EntryWrite edit = entry(null, 0L, "20", type);
        JsonNode restored = tree(finance.updateEntry(groupId, id, command, edit, member));
        assertEquals(id, id(restored));
        assertEquals(original.path("operation").path("syncId"), restored.path("operation").path("syncId"));
        assertEquals(member.getId().longValue(), restored.path("operation").path("createdByUserId").longValue());
        assertEquals(original.path("operation").path("recordedAt"), restored.path("operation").path("recordedAt"));
        assertEquals(1, restored.path("operation").path("version").longValue());
        balance(cash, type == EntryType.EXPENSE ? "80" : "120");
        assertEquals(restored, tree(finance.updateEntry(groupId, id, command, edit, member)));
        assertEquals(3, count("group_audit_event")); assertEquals(1, restoredFlag("ENTRY", id));
        assertEquals("ENTRY_RESTORE", jdbc.queryForObject("SELECT action FROM group_audit_event WHERE group_id=? ORDER BY id DESC LIMIT 1", String.class, groupId));
    }

    @Test
    void deletedCrossCurrencyTransferRestoresMoneyOnceAndPreservesMetadata() {
        JsonNode original = createTransfer(); long id = id(original); deleteTransfer(id, 0);
        UUID command = UUID.randomUUID(); TransferWrite edit = transfer(null, 0L, "25", "3500");
        JsonNode restored = tree(finance.updateTransfer(groupId, id, command, edit, member));
        assertEquals(id, id(restored));
        assertEquals(original.path("operation").path("syncId"), restored.path("operation").path("syncId"));
        assertEquals(original.path("operation").path("createdByUserId"), restored.path("operation").path("createdByUserId"));
        assertEquals(original.path("operation").path("recordedAt"), restored.path("operation").path("recordedAt"));
        balance(cash, "75"); balance(yen, "8500");
        finance.updateTransfer(groupId, id, command, edit, member);
        balance(cash, "75"); balance(yen, "8500"); assertEquals(3, count("group_audit_event"));
    }

    @Test
    void staleEntryDeletionKeepsTheNewerEditWithoutAnotherFinancialEvent() {
        long id = id(createEntry(EntryType.EXPENSE));
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "30", EntryType.EXPENSE), member);
        JsonNode prevented = tree(finance.deleteEntry(groupId, id, UUID.randomUUID(), new DeleteWrite(0L), owner));
        assertFalse(prevented.path("operation").path("deleted").booleanValue());
        assertEquals("CHANGED_SINCE_DELETE_BASE", prevented.path("operation").path("reason").asString());
        assertEquals(30, prevented.path("operation").path("serverVersion").path("amount").intValue());
        balance(cash, "70"); assertEquals(1, count("entry")); assertEquals(2, count("group_audit_event"));
    }

    @Test
    void staleTransferDeletionKeepsTheNewerEdit() {
        long id = id(createTransfer());
        finance.updateTransfer(groupId, id, UUID.randomUUID(), transfer(null, 0L, "30", "4000"), member);
        JsonNode prevented = tree(finance.deleteTransfer(groupId, id, UUID.randomUUID(), new DeleteWrite(0L), owner));
        assertFalse(prevented.path("operation").path("deleted").booleanValue());
        balance(cash, "70"); balance(yen, "9000"); assertEquals(2, count("group_audit_event"));
    }

    @Test
    void alreadyDeletedAcknowledgementDoesNotRestoreItsDeletedAccount() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0); deleteAccount(cash);
        JsonNode result = tree(finance.deleteEntry(groupId, id, UUID.randomUUID(), new DeleteWrite(0L), member));
        assertTrue(result.path("operation").path("deleted").booleanValue());
        assertFalse(accounts.existsById(cash)); assertEquals(0, count("entry")); assertEquals(2, count("group_audit_event"));
    }

    @Test
    void oldEditAgainstANewerDeletedVersionRequiresComparisonThenCanBeResolved() {
        long id = id(createEntry(EntryType.EXPENSE));
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member);
        deleteEntry(id, 1);
        GroupVersionConflictException conflict = assertThrows(GroupVersionConflictException.class,
            () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "30", EntryType.EXPENSE), member));
        assertTrue(conflict.isServerDeleted());
        assertEquals(20, ((JsonNode) conflict.getServerVersion()).path("amount").intValue());
        assertEquals(0, count("entry")); balance(cash, "100");
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 1L, "30", EntryType.EXPENSE), member);
        balance(cash, "70"); assertEquals(4, count("group_audit_event"));
    }

    @Test
    void concurrentEditAndDeleteConvergeToTheEditInEitherOrder() throws Exception {
        long id = id(createEntry(EntryType.EXPENSE));
        runTogether(() -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "30", EntryType.EXPENSE), member),
            () -> finance.deleteEntry(groupId, id, UUID.randomUUID(), new DeleteWrite(0L), owner));
        balance(cash, "70"); assertEquals(1, count("entry"));
        assertEquals(30, jdbc.queryForObject("SELECT amount FROM entry WHERE id=?", BigDecimal.class, id).intValueExact());
    }

    @Test
    void concurrentEditsAfterDeletionHaveOnlyOneWinner() throws Exception {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        var outcomes = runTogether(() -> updateStatus(id, "20"), () -> updateStatus(id, "30"));
        assertTrue(outcomes.contains(200)); assertTrue(outcomes.contains(409));
        BigDecimal amount = jdbc.queryForObject("SELECT amount FROM entry WHERE id=?", BigDecimal.class, id);
        balance(cash, new BigDecimal("100").subtract(amount).toPlainString()); assertEquals(3, count("group_audit_event"));
    }
    private int updateStatus(long id, String amount) {
        try { return finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, amount, EntryType.EXPENSE), member).responseStatus(); }
        catch (ResponseStatusException exception) { return exception.getStatusCode().value(); }
    }

    @Test
    void deletedAccountRestoresSavedBalanceOpeningBalanceAndAppearanceBeforeApplyingEdit() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        finance.adjustBalance(groupId, cash, UUID.randomUUID(), new BalanceWrite(version(cash), new BigDecimal("230"), "Counted"), owner);
        UUID syncId = accounts.findById(cash).orElseThrow().getSyncId(); deleteAccount(cash);
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member);
        Account restored = accounts.findById(cash).orElseThrow();
        assertEquals(syncId, restored.getSyncId()); assertEquals("bank", restored.getIconKey()); assertEquals("Saved account description", restored.getDescription());
        assertEquals(0, new BigDecimal("100").compareTo(restored.getOpeningBalance())); balance(cash, "210");
    }

    @Test
    void aNewOperationAlsoRestoresItsDeletedAccount() {
        deleteAccount(cash);
        finance.createEntry(groupId, UUID.randomUUID(), entry(UUID.randomUUID(), null, "5", EntryType.EXPENSE), member);
        balance(cash, "95"); assertEquals(1, count("entry")); assertEquals(1, restoredFlag("ACCOUNT", cash));
    }

    @Test
    void bothDeletedTransferAccountsAreRestoredBeforeApplyingNewAmounts() {
        long id = id(createTransfer()); deleteTransfer(id, 0); deleteAccount(cash); deleteAccount(yen);
        finance.updateTransfer(groupId, id, UUID.randomUUID(), transfer(null, 0L, "35", "4000"), member);
        balance(cash, "65"); balance(yen, "9000"); assertEquals(1, restoredFlag("ACCOUNT", cash)); assertEquals(1, restoredFlag("ACCOUNT", yen));
    }

    @Test
    void deletedCategoryRestoresItsOriginalIdAndDefaultKey() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        Category original = categories.findById(expense).orElseThrow(); String key = original.getDefaultKey(); UUID syncId = original.getSyncId();
        transactions.executeWithoutResult(status -> jdbc.update("DELETE FROM category WHERE category_id=?", expense));
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "30", EntryType.EXPENSE), member);
        Category restored = categories.findById(expense).orElseThrow(); assertEquals(key, restored.getDefaultKey()); assertEquals(syncId, restored.getSyncId());
        assertEquals(1, restored.getVersion()); balance(cash, "70");
    }

    @Test
    void existingBalanceCorrectionsAndRevokedPermissionsAreNotOverwritten() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        finance.adjustBalance(groupId, cash, UUID.randomUUID(), new BalanceWrite(version(cash), new BigDecimal("150"), "Counted"), owner);
        permissions.setPermissions(groupId, cash, member.getId(), false, false, owner);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member)).getStatusCode().value());
        assertEquals(0, count("entry")); balance(cash, "150"); assertEquals(0, restoredFlag("ENTRY", id));
    }

    @Test
    void savedAccountRestrictionsAreRestoredRatherThanReplacedByPermissiveDefaults() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        permissions.setPermissions(groupId, cash, member.getId(), false, true, owner); deleteAccount(cash);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member)).getStatusCode().value());
        assertFalse(accounts.existsById(cash)); assertEquals(0, count("entry")); assertEquals(0, restoredFlag("ACCOUNT", cash));
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), owner);
        balance(cash, "80");
    }

    @Test
    void removedMemberCannotRestoreButAnotherAuthorizedMemberKeepsOriginalAuthorship() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0); groups.leaveGroup(groupId, member);
        assertEquals(403, assertThrows(ResponseStatusException.class,
            () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member)).getStatusCode().value());
        JsonNode restored = tree(finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), owner));
        assertEquals(member.getId().longValue(), restored.path("operation").path("createdByUserId").longValue());
        assertEquals(owner.getId().longValue(), restored.path("operation").path("lastEditedByUserId").longValue());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void archivedAccountsAreNeverUnarchivedByRecovery(boolean deletedAccount) {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        finance.archiveAccount(groupId, cash, UUID.randomUUID(), new ArchiveWrite(version(cash), true), owner);
        if (deletedAccount) deleteAccount(cash);
        assertThrows(ResponseStatusException.class, () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member));
        assertEquals(0, count("entry"));
        if (deletedAccount) assertFalse(accounts.existsById(cash)); else assertNotNull(accounts.findById(cash).orElseThrow().getArchivedAt());
    }

    @Test
    void identicalRestoreStillAdvancesVersionAndSurvivesAnotherDeleteRestoreCycle() {
        JsonNode original = createEntry(EntryType.EXPENSE); long id = id(original); deleteEntry(id, 0);
        JsonNode first = tree(finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "10", EntryType.EXPENSE), member));
        assertEquals(1, first.path("operation").path("version").longValue());
        deleteEntry(id, 1);
        JsonNode second = tree(finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 1L, "10", EntryType.EXPENSE), member));
        assertEquals(2, second.path("operation").path("version").longValue()); balance(cash, "90");
        assertEquals(original.path("operation").path("recordedAt"), second.path("operation").path("recordedAt"));
    }

    @Test
    void aDifferentSyncIdCannotBeSmuggledIntoRestoration() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(UUID.randomUUID(), 0L, "20", EntryType.EXPENSE), member)).getStatusCode().value());
        assertEquals(0, count("entry")); balance(cash, "100");
    }

    @Test
    void oldMembershipGrantsDoNotFollowARejoinedMemberIntoRestoredAccounts() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0);
        permissions.setPermissions(groupId, cash, member.getId(), false, true, owner);
        deleteAccount(cash); groups.leaveGroup(groupId, member);
        var invitation = groups.inviteUser(groupId, member.getUsername(), owner);
        groups.acceptInvitation(invitation.id(), member);
        finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member);
        var effective = permissions.getPermissions(groupId, cash, owner).stream()
            .filter(p -> p.userId().equals(member.getId())).findFirst().orElseThrow();
        assertTrue(effective.ownOperations()); assertFalse(effective.otherOperations()); balance(cash, "80");
    }

    @Test
    void missingLegacyDependencyIsReportedWithoutInventingABalance() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0); deleteAccount(cash);
        transactions.executeWithoutResult(status -> jdbc.update("DELETE FROM group_deleted_entity WHERE group_id=? AND entity_type='ACCOUNT' AND entity_id=?", groupId, cash));
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
            () -> finance.updateEntry(groupId, id, UUID.randomUUID(), entry(null, 0L, "20", EntryType.EXPENSE), member));
        assertEquals(404, failure.getStatusCode().value());
        assertFalse(accounts.existsById(cash)); assertEquals(0, count("entry")); assertEquals(2, count("group_audit_event"));
    }

    @Test
    void recoveryFailureRollsBackDependenciesPermissionsBalancesAndCommandReceipt() {
        long id = id(createEntry(EntryType.EXPENSE)); deleteEntry(id, 0); deleteAccount(cash);
        doThrow(new IllegalStateException("Simulated journal failure")).when(journal).saveAndFlush(any(GroupAuditEvent.class));
        UUID command = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> finance.updateEntry(groupId, id, command, entry(null, 0L, "20", EntryType.EXPENSE), member));
        assertFalse(accounts.existsById(cash)); assertEquals(0, count("entry")); assertEquals(2, count("group_audit_event"));
        assertEquals(0, restoredFlag("ACCOUNT", cash)); assertEquals(0, restoredFlag("ENTRY", id));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sync_command WHERE user_id=? AND command_id=?", Long.class, member.getId(), command));
    }

    @Test
    void concurrentCategoryRenameAndDeleteConvergeToTheRename() throws Exception {
        var created = tree(metadata.createCategory(groupId, UUID.randomUUID(),
            new fi.haagahelia.accounting.api.dto.GroupMetadataDtos.CategoryCreate(UUID.randomUUID(), "Before", EntryType.EXPENSE, "#112233", "cart"), owner));
        long id = created.path("id").longValue();
        runTogether(() -> metadata.renameCategory(groupId, id, UUID.randomUUID(),
                new fi.haagahelia.accounting.api.dto.GroupMetadataDtos.CategoryRename(0L, "After", null), owner),
            () -> metadata.deleteCategory(groupId, id, UUID.randomUUID(), new DeleteWrite(0L), owner));
        Category category = categories.findById(id).orElseThrow();
        assertEquals("After", category.getName()); assertEquals("#112233", category.getGroupColor());
        balance(cash, "100"); assertEquals(0, count("group_audit_event"));
    }

    @Test
    void concurrentAccountNameAndAppearanceEditsHaveOneWinner() throws Exception {
        var results = runTogether(() -> metadataAccountEditStatus(false), () -> metadataAccountEditStatus(true));
        assertTrue(results.contains(200)); assertTrue(results.contains(409)); balance(cash, "100");
    }
    private int metadataAccountEditStatus(boolean appearance) {
        try {
            if (appearance) return metadata.accountAppearance(groupId, cash, UUID.randomUUID(),
                new fi.haagahelia.accounting.api.dto.GroupMetadataDtos.Appearance(0L, "#112233", "bank"), owner).responseStatus();
            return finance.updateAccount(groupId, cash, UUID.randomUUID(), new AccountWrite(null, 0L, "After", null, "EUR", "", "bank"), owner).responseStatus();
        } catch (ResponseStatusException exception) { return exception.getStatusCode().value(); }
    }

    @Test
    void failedMetadataHistoryRollsBackAccountRestorationAndPermissions() {
        deleteAccount(cash);
        doThrow(new IllegalStateException("Simulated metadata history failure")).when(journal).saveAndFlush(any(GroupAuditEvent.class));
        UUID command = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> metadata.accountAppearance(groupId, cash, command,
            new fi.haagahelia.accounting.api.dto.GroupMetadataDtos.Appearance(0L, "#112233", "bank"), owner));
        assertFalse(accounts.existsById(cash)); assertEquals(0, restoredFlag("ACCOUNT", cash));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sync_command WHERE user_id=? AND command_id=?", Long.class, owner.getId(), command));
    }

    private <T> List<T> runTogether(Callable<T> first, Callable<T> second) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2); CountDownLatch start = new CountDownLatch(1);
        try {
            Future<T> a = executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return first.call(); });
            Future<T> b = executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return second.call(); });
            start.countDown(); return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS)); }
    }
    @AfterEach
    void cleanup() {
        reset(journal); if (groupId == null) return;
        transactions.executeWithoutResult(status -> {
            // Test-only cleanup of committed fixtures in the disposable PostgreSQL database.
            jdbc.execute("ALTER TABLE group_audit_event DISABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM group_audit_event WHERE group_id=?", groupId);
            jdbc.execute("ALTER TABLE group_audit_event ENABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM entry WHERE group_id=?", groupId); jdbc.update("DELETE FROM transfer WHERE group_id=?", groupId);
            jdbc.update("DELETE FROM account WHERE group_id=?", groupId); jdbc.update("DELETE FROM budget_group WHERE id=?", groupId);
            jdbc.update("DELETE FROM sync_command WHERE user_id IN (?,?)", owner.getId(), member.getId());
            jdbc.update("DELETE FROM users WHERE id IN (?,?)", owner.getId(), member.getId());
        });
    }
}
