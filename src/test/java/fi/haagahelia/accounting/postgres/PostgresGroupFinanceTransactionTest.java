package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.EntryWrite;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresGroupFinanceTransactionTest {
    @Autowired private GroupFinanceService finance;
    @Autowired private GroupService groups;
    @Autowired private UserRepository users;
    @Autowired private BudgetGroupRepository groupRepository;
    @Autowired private AccountRepository accounts;
    @Autowired private CategoryRepository categories;
    @Autowired private GroupMembershipRepository memberships;
    @Autowired private EntryRepository entries;
    @MockitoSpyBean private GroupAuditEventRepository journal;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    private User owner;
    private User member;
    private Long groupId;
    private Long accountId;
    private Long categoryId;

    @BeforeEach
    void createCommittedFixture() {
        transactions.executeWithoutResult(status -> {
            String suffix = UUID.randomUUID().toString();
            owner = saveUser("financial_owner_" + suffix); member = saveUser("financial_member_" + suffix);
            groupId = groups.createGroup("Transactional finance", owner).id();
            BudgetGroup group = groupRepository.findById(groupId).orElseThrow();
            memberships.saveAndFlush(new GroupMembership(group, member));
            accountId = accounts.saveAndFlush(Account.forGroup("Cash", new BigDecimal("100"), "", group)).getAccount_id();
            categoryId = categories.findGroupCategories(groupId).stream().filter(c -> c.getType() == EntryType.EXPENSE).findFirst().orElseThrow().getCategory_id();
        });
    }
    private User saveUser(String name) {
        User user = new User(); user.setUsername(name); user.setPassword("unused"); user.setRoles(Set.of()); return users.saveAndFlush(user);
    }
    private EntryWrite expense(UUID syncId, Long version, String amount) {
        return new EntryWrite(syncId, version, "Expense", EntryType.EXPENSE, new BigDecimal(amount),
            LocalDateTime.of(2026, 12, 3, 10, 0), "", accountId, categoryId);
    }
    private long journalCount() { return jdbc.queryForObject("SELECT count(*) FROM group_audit_event WHERE group_id=?", Long.class, groupId); }
    private BigDecimal balance() { return jdbc.queryForObject("SELECT amount FROM account WHERE account_id=?", BigDecimal.class, accountId); }

    @Test
    void concurrentDuplicateCommandChangesMoneyAndHistoryOnce() throws Exception {
        UUID command = UUID.randomUUID(); EntryWrite request = expense(UUID.randomUUID(), null, "10");
        var results = runTogether(
            () -> finance.createEntry(groupId, command, request, member).responseBody(),
            () -> finance.createEntry(groupId, command, request, member).responseBody());
        assertEquals(results.get(0), results.get(1));
        assertEquals(0, new BigDecimal("90").compareTo(balance()));
        assertEquals(1, journalCount());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM entry WHERE group_id=?", Long.class, groupId));
    }

    @Test
    void concurrentEditsHaveOneWinnerAndDoNotApplyBothBalances() throws Exception {
        long id = json.readTree(finance.createEntry(groupId, UUID.randomUUID(), expense(UUID.randomUUID(), null, "10"), member).responseBody()).path("operation").path("id").longValue();
        var results = runTogether(() -> editStatus(id, "20"), () -> editStatus(id, "30"));
        assertTrue(results.contains(200)); assertTrue(results.contains(409));
        BigDecimal amount = jdbc.queryForObject("SELECT amount FROM entry WHERE id=?", BigDecimal.class, id);
        assertEquals(0, new BigDecimal("100").subtract(amount).compareTo(balance()));
        assertEquals(2, journalCount());
        assertEquals(1, jdbc.queryForObject("SELECT version FROM entry WHERE id=?", Long.class, id));
    }
    private int editStatus(long id, String amount) {
        try { return finance.updateEntry(groupId, id, UUID.randomUUID(), expense(null, 0L, amount), member).responseStatus(); }
        catch (ResponseStatusException exception) { return exception.getStatusCode().value(); }
    }

    @Test
    void failedJournalWriteRollsBackAlreadyFlushedOperationBalanceAndCommand() {
        doThrow(new IllegalStateException("Simulated journal storage failure")).when(journal).saveAndFlush(any(GroupAuditEvent.class));
        UUID command = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> finance.createEntry(groupId, command, expense(UUID.randomUUID(), null, "10"), member));
        assertEquals(0, new BigDecimal("100").compareTo(balance()));
        assertEquals(0, journalCount());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM entry WHERE group_id=?", Long.class, groupId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sync_command WHERE user_id=? AND command_id=?", Long.class, member.getId(), command));
    }
    private <T> List<T> runTogether(Callable<T> first, Callable<T> second) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<T> a = executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return first.call(); });
            Future<T> b = executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return second.call(); });
            start.countDown();
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS)); }
    }

    @AfterEach
    void removeCommittedTestFixture() {
        reset(journal);
        if (groupId == null) return;
        transactions.executeWithoutResult(status -> {
            // Test-only cleanup: production code cannot rewrite or remove financial history.
            jdbc.execute("ALTER TABLE group_audit_event DISABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM group_audit_event WHERE group_id=?", groupId);
            jdbc.execute("ALTER TABLE group_audit_event ENABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM entry WHERE group_id=?", groupId);
            jdbc.update("DELETE FROM transfer WHERE group_id=?", groupId);
            jdbc.update("DELETE FROM account WHERE group_id=?", groupId);
            jdbc.update("DELETE FROM budget_group WHERE id=?", groupId);
            jdbc.update("DELETE FROM sync_command WHERE user_id IN (?,?)", owner.getId(), member.getId());
            jdbc.update("DELETE FROM users WHERE id IN (?,?)", owner.getId(), member.getId());
        });
    }
}
