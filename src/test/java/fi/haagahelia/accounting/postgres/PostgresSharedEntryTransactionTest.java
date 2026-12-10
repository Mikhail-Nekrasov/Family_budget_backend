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
import fi.haagahelia.accounting.api.dto.SharedEntryDtos.Write;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresSharedEntryTransactionTest {
    @Autowired private SharedEntryService writes;
    @Autowired private PersonalShareService shares;
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private GroupService groups;
    @Autowired private UserRepository users;
    @Autowired private BudgetGroupRepository groupRepository;
    @Autowired private GroupMembershipRepository memberships;
    @Autowired private AccountRepository accounts;
    @Autowired private CategoryRepository categories;
    @MockitoSpyBean private GroupAuditEventRepository journal;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    private User owner;
    private User member;
    private Long groupId;
    private Long accountId;
    private Long shareId;
    private String key;
    private LocalDateTime date;
    private User user(String name) { User user=new User(); user.setUsername(name); user.setPassword("unused"); user.setRoles(Set.of()); return users.saveAndFlush(user); }
    @BeforeEach void fixture() {
        transactions.executeWithoutResult(status->{
            String suffix=UUID.randomUUID().toString(); owner=user("shared_owner_"+suffix); member=user("shared_member_"+suffix);
            groupId=groups.createGroup("Shared transactions",owner).id(); var group=groupRepository.findById(groupId).orElseThrow();
            memberships.saveAndFlush(new GroupMembership(group,member));
            accountId=accounts.saveAndFlush(new Account("Shared cash",new BigDecimal("100"),"",owner)).getAccount_id();
            shareId=json.readTree(shares.open(groupId,accountId,UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
            key=categories.findGroupCategories(groupId).stream().filter(c->c.getType()==EntryType.EXPENSE).findFirst().orElseThrow().getDefaultKey();
            permissions.setPermissions(groupId,accountId,member.getId(),true,false,owner);
            date = LocalDateTime.now(java.time.Clock.systemUTC());
        });
    }
    private Write expense(UUID id,Long version,String amount) { return new Write(id,version,"Expense",EntryType.EXPENSE,new BigDecimal(amount),date,"",null,key); }
    private BigDecimal balance() { return jdbc.queryForObject("SELECT amount FROM account WHERE account_id=?",BigDecimal.class,accountId); }
    private long journalCount() { return jdbc.queryForObject("SELECT count(*) FROM group_audit_event WHERE group_id=? AND financial",Long.class,groupId); }
    private <T> List<T> together(Callable<T> first,Callable<T> second) throws Exception {
        ExecutorService executor=Executors.newFixedThreadPool(2); CountDownLatch start=new CountDownLatch(1);
        try {
            var a=executor.submit(()->{ assertTrue(start.await(10,TimeUnit.SECONDS)); return first.call(); });
            var b=executor.submit(()->{ assertTrue(start.await(10,TimeUnit.SECONDS)); return second.call(); }); start.countDown();
            return List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS)); }
    }
    @Test void simultaneousRetryPostsMoneyAndAuditOnce() throws Exception {
        UUID command=UUID.randomUUID(); Write request=expense(UUID.randomUUID(),null,"10");
        var result=together(()->writes.create(groupId,shareId,command,request,member).responseBody(),()->writes.create(groupId,shareId,command,request,member).responseBody());
        assertEquals(result.get(0),result.get(1)); assertEquals(0,balance().compareTo(new BigDecimal("90"))); assertEquals(1,journalCount());
    }
    private int edit(UUID syncId,String amount) {
        try { return writes.update(groupId,shareId,syncId,UUID.randomUUID(),expense(syncId,0L,amount),member).responseStatus(); }
        catch(ResponseStatusException error) { return error.getStatusCode().value(); }
    }
    @Test void competingEditsHaveOneWinnerWithoutDoubleBalanceChange() throws Exception {
        UUID id=UUID.randomUUID(); writes.create(groupId,shareId,UUID.randomUUID(),expense(id,null,"10"),member);
        var result=together(()->edit(id,"20"),()->edit(id,"30")); assertTrue(result.contains(200)); assertTrue(result.contains(409));
        BigDecimal amount=jdbc.queryForObject("SELECT amount FROM entry WHERE sync_id=?",BigDecimal.class,id);
        assertEquals(0,new BigDecimal("100").subtract(amount).compareTo(balance())); assertEquals(2,journalCount());
    }
    @Test void revokingPermissionAndSavingSerializeOnSelectedGroup() throws Exception {
        UUID id=UUID.randomUUID();
        var result=together(()->{
            try { return writes.create(groupId,shareId,UUID.randomUUID(),expense(id,null,"10"),member).responseStatus(); }
            catch(ResponseStatusException error) { return error.getStatusCode().value(); }
        },()->{ permissions.setPermissions(groupId,accountId,member.getId(),false,false,owner); return 204; });
        assertTrue(result.contains(204)); assertTrue(result.contains(201) || result.contains(403));
        boolean created=result.contains(201); assertEquals(0,balance().compareTo(new BigDecimal(created?"90":"100")));
        assertThrows(ResponseStatusException.class,()->writes.create(groupId,shareId,UUID.randomUUID(),expense(UUID.randomUUID(),null,"1"),member));
    }
    @Test void journalFailureRollsBackFinancialSourceProjectionEventAndReceipt() {
        UUID id=UUID.randomUUID(),command=UUID.randomUUID();
        doThrow(new IllegalStateException("Simulated journal failure")).when(journal).saveAndFlush(any(GroupAuditEvent.class));
        assertThrows(IllegalStateException.class,()->writes.create(groupId,shareId,command,expense(id,null,"10"),member));
        assertEquals(0,balance().compareTo(new BigDecimal("100"))); assertEquals(0,journalCount());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM entry WHERE sync_id=?",Integer.class,id));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM personal_event WHERE sync_id=?",Integer.class,id));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM group_disclosed_operation WHERE share_id=?",Integer.class,shareId));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM sync_command WHERE user_id=? AND command_id=?",Integer.class,member.getId(),command));
    }
    @AfterEach void cleanup() {
        reset(journal); if(groupId==null) return;
        transactions.executeWithoutResult(status->{
            // Test-only cleanup bypasses immutable financial history after assertions.
            jdbc.execute("ALTER TABLE group_audit_event DISABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM group_audit_event WHERE group_id=?",groupId);
            jdbc.execute("ALTER TABLE group_audit_event ENABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM group_disclosed_operation WHERE share_id=?",shareId);
            jdbc.update("DELETE FROM budget_group WHERE id=?",groupId);
            jdbc.update("DELETE FROM entry WHERE user_id=?",owner.getId());
            jdbc.update("DELETE FROM category WHERE user_id=?",owner.getId());
            jdbc.update("DELETE FROM account WHERE user_id=?",owner.getId());
            jdbc.update("DELETE FROM sync_command WHERE user_id IN (?,?)",owner.getId(),member.getId());
            jdbc.update("DELETE FROM sync_tombstone WHERE user_id IN (?,?)",owner.getId(),member.getId());
            jdbc.update("DELETE FROM users WHERE id IN (?,?)",owner.getId(),member.getId());
        });
    }
}
