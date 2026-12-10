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
import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.*;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresCrossBudgetTransactionTest {
    @Autowired private CrossBudgetTransferService transfers;
    @Autowired private CrossBudgetEntryMoveService moves;
    @Autowired private SharedEntryService entries;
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
    private Long personal;
    private Long communal;
    private Long other;
    private Long share;
    private String key;
    private Long category;
    private static final LocalDateTime DATE=LocalDateTime.of(2026,1,1,10,0);
    private User user(String name) { User user=new User(); user.setUsername(name); user.setPassword("unused"); user.setRoles(Set.of()); return users.saveAndFlush(user); }
    @BeforeEach void fixture() {
        transactions.executeWithoutResult(status->{
            String suffix=UUID.randomUUID().toString(); owner=user("cross_owner_"+suffix); member=user("cross_member_"+suffix);
            groupId=groups.createGroup("Cross transactions",owner).id(); var group=groupRepository.findById(groupId).orElseThrow();
            memberships.saveAndFlush(new GroupMembership(group,member));
            personal=accounts.saveAndFlush(new Account("Personal",new BigDecimal("100"),"",owner)).getAccount_id();
            communal=accounts.saveAndFlush(Account.forGroup("Communal",new BigDecimal("100"),"",group)).getAccount_id();
            other=accounts.saveAndFlush(Account.forGroup("Other",new BigDecimal("100"),"",group)).getAccount_id();
            share=json.readTree(shares.open(groupId,personal,UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
            var template=categories.findGroupCategories(groupId).stream().filter(c->c.getType()==EntryType.EXPENSE).findFirst().orElseThrow(); key=template.getDefaultKey(); category=template.getCategory_id();
            permissions.setPermissions(groupId,personal,member.getId(),true,false,owner);
        });
    }
    private TransferWrite transfer(UUID id,Long version,String amount) { return new TransferWrite(id,version,personal,communal,new BigDecimal(amount),null,DATE,""); }
    private BigDecimal balance(Long account) { return jdbc.queryForObject("SELECT amount FROM account WHERE account_id=?",BigDecimal.class,account); }
    private long journalCount() { return jdbc.queryForObject("SELECT count(*) FROM group_audit_event WHERE group_id=? AND financial",Long.class,groupId); }
    private <T> List<T> together(Callable<T> first,Callable<T> second) throws Exception {
        ExecutorService executor=Executors.newFixedThreadPool(2); CountDownLatch start=new CountDownLatch(1);
        try {
            var a=executor.submit(()->{ assertTrue(start.await(10,TimeUnit.SECONDS)); return first.call(); });
            var b=executor.submit(()->{ assertTrue(start.await(10,TimeUnit.SECONDS)); return second.call(); }); start.countDown();
            return List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS)); }
    }
    @Test void simultaneousRetryPostsTwoLegsAndAuditOnce() throws Exception {
        UUID command=UUID.randomUUID(); TransferWrite request=transfer(UUID.randomUUID(),null,"10");
        var result=together(()->transfers.create(groupId,command,request,member).responseBody(),()->transfers.create(groupId,command,request,member).responseBody());
        assertEquals(result.get(0),result.get(1)); assertEquals(0,balance(personal).compareTo(new BigDecimal("90")));
        assertEquals(0,balance(communal).compareTo(new BigDecimal("110"))); assertEquals(1,journalCount());
    }
    private int edit(UUID id,String amount) {
        try { return transfers.update(groupId,id,UUID.randomUUID(),transfer(id,0L,amount),member).responseStatus(); }
        catch(ResponseStatusException error) { return error.getStatusCode().value(); }
    }
    @Test void competingTransferEditsHaveOneWinnerAndConserveMoney() throws Exception {
        UUID id=UUID.randomUUID(); transfers.create(groupId,UUID.randomUUID(),transfer(id,null,"10"),member);
        var result=together(()->edit(id,"20"),()->edit(id,"30")); assertTrue(result.contains(200)); assertTrue(result.contains(409));
        assertEquals(0,new BigDecimal("200").compareTo(balance(personal).add(balance(communal)))); assertEquals(2,journalCount());
    }
    @Test void journalFailureRollsBackBothBalancesTransferProjectionAndReceipt() {
        UUID id=UUID.randomUUID(),command=UUID.randomUUID();
        doThrow(new IllegalStateException("Simulated journal failure")).when(journal).saveAndFlush(any(GroupAuditEvent.class));
        assertThrows(IllegalStateException.class,()->transfers.create(groupId,command,transfer(id,null,"10"),member));
        assertEquals(0,balance(personal).compareTo(new BigDecimal("100"))); assertEquals(0,balance(communal).compareTo(new BigDecimal("100")));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM transfer WHERE sync_id=?",Integer.class,id));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM personal_event WHERE sync_id=?",Integer.class,id));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM sync_command WHERE user_id=? AND command_id=?",Integer.class,member.getId(),command));
    }
    private int move(UUID id,Long target) {
        try { return moves.move(groupId,id,UUID.randomUUID(),new Move(0L,target,category,null),member).responseStatus(); }
        catch(ResponseStatusException error) { return error.getStatusCode().value(); }
    }
    @Test void competingMovesDoNotDuplicateEntryOrReverseSourceTwice() throws Exception {
        UUID id=UUID.randomUUID(); entries.create(groupId,share,UUID.randomUUID(),new fi.haagahelia.accounting.api.dto.SharedEntryDtos.Write(
            id,null,"Entry",EntryType.EXPENSE,BigDecimal.TEN,LocalDateTime.now(java.time.Clock.systemUTC()),"",null,key),member);
        var result=together(()->move(id,communal),()->move(id,other)); assertTrue(result.contains(200)); assertTrue(result.contains(409));
        assertEquals(0,balance(personal).compareTo(new BigDecimal("100"))); assertEquals(0,new BigDecimal("190").compareTo(balance(communal).add(balance(other))));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM entry WHERE sync_id=?",Integer.class,id));
        assertEquals(member.getId(),jdbc.queryForObject("SELECT created_by FROM entry WHERE sync_id=?",Long.class,id));
    }
    @AfterEach void cleanup() {
        reset(journal); if(groupId==null) return;
        transactions.executeWithoutResult(status->{
            jdbc.update("DELETE FROM transfer WHERE bridge_group_id=?",groupId);
            // Test-only cleanup follows assertions; production financial history stays immutable.
            jdbc.execute("ALTER TABLE group_audit_event DISABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM group_audit_event WHERE group_id=?",groupId);
            jdbc.execute("ALTER TABLE group_audit_event ENABLE TRIGGER group_audit_event_immutable");
            jdbc.update("DELETE FROM context_transfer_tombstone WHERE group_id=?",groupId);
            jdbc.update("DELETE FROM entry WHERE user_id=? OR group_id=?",owner.getId(),groupId);
            jdbc.update("DELETE FROM group_disclosed_operation WHERE share_id=?",share);
            jdbc.update("DELETE FROM account WHERE group_id=?",groupId);
            jdbc.update("DELETE FROM budget_group WHERE id=?",groupId);
            jdbc.update("DELETE FROM category WHERE user_id=?",owner.getId()); jdbc.update("DELETE FROM account WHERE user_id=?",owner.getId());
            jdbc.update("DELETE FROM sync_command WHERE user_id IN (?,?)",owner.getId(),member.getId());
            jdbc.update("DELETE FROM sync_tombstone WHERE user_id IN (?,?)",owner.getId(),member.getId());
            jdbc.update("DELETE FROM users WHERE id IN (?,?)",owner.getId(),member.getId());
        });
    }
}
