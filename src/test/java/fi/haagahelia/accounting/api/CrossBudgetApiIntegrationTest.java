package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.DeleteWrite;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CrossBudgetApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private PersonalShareService shares;
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private JsonMapper json;
    @Autowired private JdbcTemplate jdbc;
    private BudgetGroup group;
    private Account personal;
    private Account communal;
    private Category category;
    private Category groupCategory;
    private User member;
    private long share;
    private LocalDateTime date;
    private String root() { return "/api/groups/"+group.getId()+"/cross-budget"; }
    private ResultActions send(User actor,MockHttpServletRequestBuilder request,Object body) throws Exception {
        return mockMvc.perform(request.with(user(actor.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
    private JsonNode tree(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    private TransferWrite transfer(UUID id,Long version,Account from,Account to,String amount,String target) {
        return new TransferWrite(id,version,from.getAccount_id(),to.getAccount_id(),amount==null?null:new BigDecimal(amount),target==null?null:new BigDecimal(target),date,"Transfer note");
    }
    private ResultActions create(User actor,UUID command,TransferWrite request) throws Exception { return send(actor,post(root()+"/transfers/commands/"+command),request); }
    private ResultActions edit(User actor,UUID id,TransferWrite request) throws Exception { return send(actor,put(root()+"/transfers/"+id+"/commands/"+UUID.randomUUID()),request); }
    private ResultActions remove(User actor,UUID id,long version) throws Exception { return send(actor,post(root()+"/transfers/"+id+"/delete/commands/"+UUID.randomUUID()),new DeleteWrite(version)); }
    private BigDecimal balance(Account a) { return accountRepository.findById(a.getAccount_id()).orElseThrow().getAmount(); }
    private void balance(Account a,String amount) { assertEquals(0,balance(a).compareTo(new BigDecimal(amount))); }
    private Entry expense(EntryType type) {
        Category chosen=type==EntryType.EXPENSE?category:categoryRepository.saveAndFlush(Category.fromTemplate("Income",EntryType.INCOME,owner,
            categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==EntryType.INCOME).findFirst().orElseThrow().getDefaultKey()));
        Entry entry=new Entry("Entry",type,BigDecimal.TEN,date,"Entry note",chosen,personal,owner); entry.recordCreation(owner); entry.setLastEditedBy(owner);
        personal.setAmount(personal.getAmount().add(type==EntryType.INCOME?BigDecimal.TEN:BigDecimal.TEN.negate()));
        return entryRepository.saveAndFlush(entry);
    }
    private ResultActions move(User actor,UUID id,UUID command,long version,Account target,Long categoryId,String key) throws Exception {
        return send(actor,post(root()+"/entries/"+id+"/move/commands/"+command),new Move(version,target.getAccount_id(),categoryId,key));
    }
    @BeforeEach void fixture() {
        group=groupRepository.findById(groups.createGroup("Cross budget",owner).id()).orElseThrow(); member=createUser("cross_budget_member");
        membershipRepository.saveAndFlush(new GroupMembership(group,member));
        communal=accountRepository.saveAndFlush(Account.forGroup("Group cash",new BigDecimal("100"),"",group));
        personal=accountRepository.saveAndFlush(new Account("Private bank name",new BigDecimal("100"),"",owner));
        groupCategory=categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==EntryType.EXPENSE).findFirst().orElseThrow();
        category=categoryRepository.saveAndFlush(Category.fromTemplate("Owner default rename",EntryType.EXPENSE,owner,groupCategory.getDefaultKey()));
        share=json.readTree(shares.open(group.getId(),personal.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
        date = LocalDateTime.now(Clock.systemUTC()).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }
    @Test void personalToGroupTransferIsAtomicAndIdempotent() throws Exception {
        UUID id=UUID.randomUUID(),command=UUID.randomUUID(); TransferWrite request=transfer(id,null,personal,communal,"10",null);
        JsonNode first=tree(create(owner,command,request).andExpect(status().isCreated())); assertEquals(2,first.path("legs").size());
        assertEquals(first,tree(create(owner,command,request).andExpect(status().isCreated()))); balance(personal,"90"); balance(communal,"110");
        assertEquals(owner.getId(),transferRepository.findBySyncId(id).orElseThrow().getCreatedBy().getId());
    }
    @Test void groupToUnsharedOwnPersonalAccountShowsOnlyGroupSide() throws Exception {
        shares.close(group.getId(),share,UUID.randomUUID(),owner); personal=accountRepository.findById(personal.getAccount_id()).orElseThrow();
        personal.setCurrencyCode("USD"); accountRepository.flush();
        UUID id=UUID.randomUUID(); String body=create(owner,UUID.randomUUID(),transfer(id,null,communal,personal,"10","13.5"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.legs.length()").value(1)).andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("Private bank name")); assertFalse(body.contains(personal.getSyncId().toString())); assertFalse(body.contains("13.5")); assertFalse(body.contains("USD"));
        balance(communal,"90"); balance(personal,"113.5");
        String privateBody=mockMvc.perform(get("/api/transfers").with(user(owner.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(privateBody.contains("Group cash")); assertTrue(privateBody.contains("13.5"));
        String web=mockMvc.perform(get("/transfers").with(user(owner.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(web.contains("Group cash")); assertTrue(web.contains("External account"));
        String payload=jdbc.queryForObject("SELECT payload::text FROM sync_personal_entity WHERE user_id=? AND entity_type='TRANSFER' AND sync_id=?",String.class,owner.getId(),id);
        assertFalse(payload.contains(communal.getSyncId().toString())); assertFalse(payload.contains("Group cash"));
        assertTrue(json.readTree(payload).path("amount").isNull()); assertTrue(json.readTree(payload).path("readOnly").asBoolean());
    }
    @Test void readOnlyDestinationCannotReceiveTransferFromParticipant() throws Exception {
        create(member,UUID.randomUUID(),transfer(UUID.randomUUID(),null,communal,personal,"10",null)).andExpect(status().isForbidden());
        balance(communal,"100"); balance(personal,"100"); assertEquals(0,transferRepository.count());
    }
    @Test void transfersBetweenDifferentPersonalOwnersRequireBothPermissions() throws Exception {
        Account other=accountRepository.saveAndFlush(new Account("Member bank",new BigDecimal("100"),"",member));
        shares.open(group.getId(),other.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),member);
        create(owner,UUID.randomUUID(),transfer(UUID.randomUUID(),null,personal,other,"10",null)).andExpect(status().isForbidden());
        permissions.setPermissions(group.getId(),other.getAccount_id(),owner.getId(),true,false,member);
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,other,"10",null)).andExpect(status().isCreated());
        balance(personal,"90"); balance(other,"110");
        String payload=jdbc.queryForObject("SELECT payload::text FROM sync_personal_entity WHERE user_id=? AND entity_type='TRANSFER' AND sync_id=?",String.class,member.getId(),id);
        assertFalse(payload.contains(personal.getSyncId().toString())); assertFalse(payload.contains("Private bank name"));
    }
    @Test void onlySenderCanEditAndEitherParticipantCanDeleteAnInterUserTransfer() throws Exception {
        Account firstRecipient = accountRepository.saveAndFlush(new Account("First recipient", new BigDecimal("100"), "", member));
        User nextMember = createUser("next_transfer_recipient");
        membershipRepository.saveAndFlush(new GroupMembership(group, nextMember));
        Account nextRecipient = accountRepository.saveAndFlush(new Account("Next recipient", new BigDecimal("100"), "", nextMember));
        shares.open(group.getId(), firstRecipient.getAccount_id(), UUID.randomUUID(), new Open(null, false, false), member);
        shares.open(group.getId(), nextRecipient.getAccount_id(), UUID.randomUUID(), new Open(null, false, false), nextMember);
        permissions.setPermissions(group.getId(), personal.getAccount_id(), member.getId(), true, false, owner);
        permissions.setPermissions(group.getId(), firstRecipient.getAccount_id(), owner.getId(), true, false, member);
        permissions.setPermissions(group.getId(), nextRecipient.getAccount_id(), owner.getId(), true, false, nextMember);
        create(member, UUID.randomUUID(), transfer(UUID.randomUUID(), null, personal, firstRecipient, "10", null))
            .andExpect(status().isForbidden());
        shares.close(group.getId(), share, UUID.randomUUID(), owner);

        UUID id = UUID.randomUUID();
        create(owner, UUID.randomUUID(), transfer(id, null, personal, firstRecipient, "10", null)).andExpect(status().isCreated());
        String participant = jdbc.queryForObject("SELECT details::text FROM sync_transfer_participant WHERE sync_id=? AND user_id=?",
            String.class, id, member.getId());
        JsonNode receiverView = json.readTree(participant);
        assertEquals("Private bank name", receiverView.path("source").path("name").asString());
        assertFalse(receiverView.path("canEdit").asBoolean());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sync_transfer_participant WHERE sync_id=? AND user_id=?",
            Integer.class, id, nextMember.getId()));
        edit(member, id, transfer(id, 0L, personal, firstRecipient, "20", null)).andExpect(status().isForbidden());
        edit(owner, id, transfer(id, 0L, personal, nextRecipient, "20", null)).andExpect(status().isOk());
        balance(personal, "80"); balance(firstRecipient, "100"); balance(nextRecipient, "120");
        remove(nextMember, id, 1).andExpect(status().isOk());
        balance(personal, "100"); balance(nextRecipient, "100");
    }

    @Test void editsDeletionAndRestorationPreserveMoneyAndAuthor() throws Exception {
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,communal,"10",null)).andExpect(status().isCreated());
        Instant recorded=transferRepository.findBySyncId(id).orElseThrow().getRecordedAt();
        edit(owner,id,transfer(id,0L,personal,communal,"20",null)).andExpect(status().isOk()); balance(personal,"80"); balance(communal,"120");
        remove(owner,id,0).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(false));
        remove(owner,id,1).andExpect(status().isOk()); balance(personal,"100"); balance(communal,"100");
        edit(owner,id,transfer(id,1L,personal,communal,"25",null)).andExpect(status().isOk()); balance(personal,"75"); balance(communal,"125");
        Transfer restored=transferRepository.findBySyncId(id).orElseThrow(); assertEquals(recorded,restored.getRecordedAt()); assertEquals(owner.getId(),restored.getCreatedBy().getId());
    }
    @Test void closedPersonalSideFreezesItsSnapshotAndBlocksOtherWriters() throws Exception {
        permissions.setPermissions(group.getId(),personal.getAccount_id(),member.getId(),true,false,owner);
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,communal,"10",null)).andExpect(status().isCreated());
        shares.close(group.getId(),share,UUID.randomUUID(),owner);
        edit(member,id,transfer(id,0L,personal,communal,"20",null)).andExpect(status().isForbidden());
        mockMvc.perform(get(root()+"/transfers/"+id).with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.legs.length()").value(2));
        balance(personal,"90"); balance(communal,"110");
    }
    @Test void privateApiCannotDeleteMixedTransferOnOtherGroupsAuthority() throws Exception {
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,communal,"10",null)).andExpect(status().isCreated());
        transferRepository.findBySyncId(id).orElseThrow();
        send(owner,post("/api/sync/transfers/"+UUID.randomUUID()+"/delete"),new fi.haagahelia.accounting.api.dto.SyncDeleteTransferRequest(id,0L)).andExpect(status().isNotFound());
        balance(personal,"90"); balance(communal,"110");
    }
    @Test void transfersEnforceCurrencyPrecisionAndTwoAmounts() throws Exception {
        personal.setCurrencyCode("USD"); accountRepository.flush();
        create(owner,UUID.randomUUID(),transfer(UUID.randomUUID(),null,communal,personal,"10",null)).andExpect(status().isBadRequest());
        create(owner,UUID.randomUUID(),transfer(UUID.randomUUID(),null,communal,personal,"10","12.345")).andExpect(status().isBadRequest());
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,communal,personal,"10","12.34")).andExpect(status().isCreated());
        balance(personal,"112.34"); balance(communal,"90");
    }
    @Test void unsharedOtherUsersAccountAndOtherGroupAccountAreRejected() throws Exception {
        Account hidden=accountRepository.saveAndFlush(new Account("Hidden other account",BigDecimal.ZERO,"",member));
        create(owner,UUID.randomUUID(),transfer(UUID.randomUUID(),null,communal,hidden,"1",null)).andExpect(status().isForbidden());
        BudgetGroup second=groupRepository.findById(groups.createGroup("Other",owner).id()).orElseThrow(); Account foreign=accountRepository.saveAndFlush(Account.forGroup("Other group",BigDecimal.ZERO,"",second));
        create(owner,UUID.randomUUID(),transfer(UUID.randomUUID(),null,personal,foreign,"1",null)).andExpect(status().isForbidden());
    }
    @ParameterizedTest @EnumSource(EntryType.class)
    void movingEntryAcrossBudgetsAndBackPreservesIdentityAndAuthor(EntryType type) throws Exception {
        Entry entry=expense(type); long id=entry.getId(); UUID syncId=entry.getSyncId(); Instant recorded=entry.getRecordedAt();
        Category target=categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==type).findFirst().orElseThrow();
        UUID command=UUID.randomUUID();
        JsonNode first=tree(move(owner,syncId,command,0,communal,target.getCategory_id(),null).andExpect(status().isOk()));
        assertEquals(first,tree(move(owner,syncId,command,0,communal,target.getCategory_id(),null).andExpect(status().isOk())));
        balance(personal,"100"); balance(communal,type==EntryType.EXPENSE?"90":"110");
        Entry moved=entryRepository.findById(id).orElseThrow(); assertEquals(group.getId(),moved.getGroup().getId()); assertNull(moved.getUser()); assertEquals(recorded,moved.getRecordedAt());
        move(owner,syncId,UUID.randomUUID(),1,personal,null,target.getDefaultKey()).andExpect(status().isOk());
        Entry returned=entryRepository.findById(id).orElseThrow(); assertEquals(syncId,returned.getSyncId()); assertEquals(owner.getId(),returned.getUser().getId());
        assertEquals(owner.getId(),returned.getCreatedBy().getId()); assertEquals(recorded,returned.getRecordedAt()); balance(communal,"100"); balance(personal,type==EntryType.EXPENSE?"90":"110");
    }
    @Test void entryMoveRequiresEditPermissionAndKeepsAmountAcrossCurrencies() throws Exception {
        Entry entry=expense(EntryType.EXPENSE); permissions.setPermissions(group.getId(),personal.getAccount_id(),member.getId(),false,true,owner);
        move(member,entry.getSyncId(),UUID.randomUUID(),0,communal,groupCategory.getCategory_id(),null).andExpect(status().isForbidden());
        permissions.setPermissions(group.getId(),communal.getAccount_id(),member.getId(),false,true,owner);
        communal.setCurrencyCode("USD"); accountRepository.flush();
        move(member,entry.getSyncId(),UUID.randomUUID(),0,communal,groupCategory.getCategory_id(),null).andExpect(status().isOk());
        balance(personal,"100"); balance(communal,"90");
    }
    @Test void closedOtherGroupSnapshotIsNotRewrittenByMove() throws Exception {
        BudgetGroup second=groupRepository.findById(groups.createGroup("Retained",owner).id()).orElseThrow();
        long secondShare=json.readTree(shares.open(second.getId(),personal.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
        date = LocalDateTime.now(Clock.systemUTC()).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Entry entry=expense(EntryType.EXPENSE); shares.close(second.getId(),secondShare,UUID.randomUUID(),owner);
        move(owner,entry.getSyncId(),UUID.randomUUID(),0,communal,groupCategory.getCategory_id(),null).andExpect(status().isOk());
        assertFalse(shares.entryProjection(second.getId(),secondShare,entry.getSyncId(),owner).deleted());
        assertTrue(shares.entryProjection(group.getId(),share,entry.getSyncId(),owner).deleted());
    }
    @Test void moveToUnsharedPrivateBudgetDoesNotWriteItsCategoryOrNameToGroupJournal() throws Exception {
        Entry entry=expense(EntryType.EXPENSE); move(owner,entry.getSyncId(),UUID.randomUUID(),0,communal,groupCategory.getCategory_id(),null).andExpect(status().isOk());
        shares.close(group.getId(),share,UUID.randomUUID(),owner);
        Category secret=categoryRepository.saveAndFlush(new Category("Secret private category",EntryType.EXPENSE,owner));
        move(owner,entry.getSyncId(),UUID.randomUUID(),1,personal,secret.getCategory_id(),null).andExpect(status().isOk());
        String audit=mockMvc.perform(get("/api/groups/"+group.getId()+"/financial-history").with(user(member.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(audit.contains("Secret private category")); assertFalse(audit.contains("Private bank name")); assertFalse(audit.contains("\"balance\":"));
    }
    @Test void hiddenGapFieldsCannotBeDisclosedByAnotherParticipantThroughMove() throws Exception {
        Entry entry=expense(EntryType.EXPENSE); shares.close(group.getId(),share,UUID.randomUUID(),owner);
        entry=entryRepository.findById(entry.getId()).orElseThrow(); entry.setDescription("Hidden private note"); entryRepository.flush();
        long version=shares.list(group.getId(),owner).get(0).version(); shares.open(group.getId(),personal.getAccount_id(),UUID.randomUUID(),new Open(version,false,false),owner);
        permissions.setPermissions(group.getId(),personal.getAccount_id(),member.getId(),false,true,owner);
        permissions.setPermissions(group.getId(),communal.getAccount_id(),member.getId(),false,true,owner);
        move(member,entry.getSyncId(),UUID.randomUUID(),1,communal,groupCategory.getCategory_id(),null).andExpect(status().isConflict());
        assertNull(entryRepository.findById(entry.getId()).orElseThrow().getGroup());
    }
    @Test void staleMovesAndArchivedTargetsDoNotChangeBalances() throws Exception {
        Entry entry=expense(EntryType.EXPENSE);
        move(owner,entry.getSyncId(),UUID.randomUUID(),2,communal,groupCategory.getCategory_id(),null).andExpect(status().isConflict());
        communal.setArchivedAt(Instant.now()); accountRepository.flush();
        move(owner,entry.getSyncId(),UUID.randomUUID(),0,communal,groupCategory.getCategory_id(),null).andExpect(status().isConflict());
        balance(personal,"90"); balance(communal,"100");
    }
    @Test void anotherGroupCannotGrantPermissionToDebitSomeoneElsesAccount() throws Exception {
        Account other=accountRepository.saveAndFlush(new Account("Other owned",new BigDecimal("100"),"",owner));
        shares.open(group.getId(),other.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner);
        permissions.setPermissions(group.getId(),personal.getAccount_id(),member.getId(),true,false,owner);
        permissions.setPermissions(group.getId(),other.getAccount_id(),member.getId(),true,false,owner);
        BudgetGroup second=groupRepository.findById(groups.createGroup("Other context",owner).id()).orElseThrow();
        membershipRepository.saveAndFlush(new GroupMembership(second,member));
        shares.open(second.getId(),personal.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner);
        shares.open(second.getId(),other.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner);
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,other,"10",null)).andExpect(status().isCreated());
        String url="/api/groups/"+second.getId()+"/cross-budget/transfers/"+id+"/commands/"+UUID.randomUUID();
        send(member,put(url),transfer(id,0L,personal,other,"20",null)).andExpect(status().isForbidden());
        permissions.setPermissions(second.getId(),personal.getAccount_id(),member.getId(),true,false,owner);
        permissions.setPermissions(second.getId(),other.getAccount_id(),member.getId(),true,false,owner);
        send(member,put(url),transfer(id,0L,personal,other,"20",null)).andExpect(status().isForbidden());
        assertEquals(group.getId(),transferRepository.findBySyncId(id).orElseThrow().getBridgeGroup().getId());
        balance(personal,"90"); balance(other,"110");
    }
    @Test void existingDisclosedPrivateTransferCanUseScopedWriteApi() throws Exception {
        Account other=accountRepository.saveAndFlush(new Account("Other owned",new BigDecimal("100"),"",owner));
        shares.open(group.getId(),other.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner);
        Transfer legacy=new Transfer(personal,other,BigDecimal.TEN,"Transfer note"); legacy.setDateTime(date); legacy.recordCreation(owner);
        personal.setAmount(new BigDecimal("90")); other.setAmount(new BigDecimal("110")); transferRepository.saveAndFlush(legacy);
        edit(owner,legacy.getSyncId(),transfer(legacy.getSyncId(),0L,personal,other,"20",null)).andExpect(status().isOk());
        balance(personal,"80"); balance(other,"120");
        assertNotNull(transferRepository.findBySyncId(legacy.getSyncId()).orElseThrow().getBridgeGroup());
    }
    @Test void groupOriginEntryRetainsOriginalCreationInstantWhenMoved() throws Exception {
        Entry groupEntry=Entry.forGroup("Group origin",EntryType.EXPENSE,BigDecimal.TEN,date,"Note",groupCategory,communal,group); groupEntry.recordCreation(owner);
        communal.setAmount(new BigDecimal("90")); entryRepository.saveAndFlush(groupEntry);
        Instant origin=jdbc.queryForObject("SELECT created_at FROM personal_event_origin WHERE entity_type='ENTRY' AND sync_id=?",java.sql.Timestamp.class,groupEntry.getSyncId()).toInstant();
        move(owner,groupEntry.getSyncId(),UUID.randomUUID(),0,personal,null,groupCategory.getDefaultKey()).andExpect(status().isOk());
        Instant after=jdbc.queryForObject("SELECT created_at FROM personal_event_origin WHERE entity_type='ENTRY' AND sync_id=?",java.sql.Timestamp.class,groupEntry.getSyncId()).toInstant();
        assertEquals(origin,after); assertEquals(groupEntry.getRecordedAt(),after); balance(communal,"100"); balance(personal,"90");
    }
    @Test void archivedSideBlocksTransferAndCsrfIsRequired() throws Exception {
        communal.setArchivedAt(Instant.now()); accountRepository.flush();
        create(owner,UUID.randomUUID(),transfer(UUID.randomUUID(),null,personal,communal,"10",null)).andExpect(status().isConflict());
        mockMvc.perform(post(root()+"/transfers/commands/"+UUID.randomUUID()).with(user(owner.getUsername())).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(transfer(UUID.randomUUID(),null,personal,communal,"10",null)))).andExpect(status().isForbidden());
        balance(personal,"100"); balance(communal,"100");
    }

    @Test void personalDeletionAfterClosureDoesNotRemoveGroupRetainedTransferFromList() throws Exception {
        Account other=accountRepository.saveAndFlush(new Account("Other owned",new BigDecimal("100"),"",owner));
        long otherShare=json.readTree(shares.open(group.getId(),other.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,other,"10",null)).andExpect(status().isCreated());
        shares.close(group.getId(),share,UUID.randomUUID(),owner); shares.close(group.getId(),otherShare,UUID.randomUUID(),owner);
        send(owner,post("/api/sync/transfers/"+UUID.randomUUID()+"/delete"),new fi.haagahelia.accounting.api.dto.SyncDeleteTransferRequest(id,0L)).andExpect(status().isOk());
        mockMvc.perform(get(root()+"/transfers").with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.content[0].deleted").value(false));
        mockMvc.perform(get(root()+"/transfers/"+id).with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(false));
    }
    @Test void deletingEmptySourceAccountsDoesNotEraseKnownTransferHistory() throws Exception {
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,communal,"10",null)).andExpect(status().isCreated());
        remove(owner,id,0).andExpect(status().isOk());
        communal=accountRepository.findById(communal.getAccount_id()).orElseThrow();
        jdbc.update("DELETE FROM account WHERE account_id=?",communal.getAccount_id());
        mockMvc.perform(get(root()+"/transfers/"+id).with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true)).andExpect(jsonPath("$.legs.length()").value(2));
    }

    @Test void crossBudgetHistoryFreezesGroupAccountCurrencyEvenAfterTransferWasDeleted() throws Exception {
        UUID id=UUID.randomUUID(); create(owner,UUID.randomUUID(),transfer(id,null,personal,communal,"10",null)).andExpect(status().isCreated());
        remove(owner,id,0).andExpect(status().isOk()); communal=accountRepository.findById(communal.getAccount_id()).orElseThrow();
        var request=new fi.haagahelia.accounting.api.dto.GroupFinanceDtos.AccountWrite(null,communal.getVersion(),communal.getName(),null,"USD","",null);
        send(owner,put("/api/groups/"+group.getId()+"/owned-accounts/"+communal.getAccount_id()+"/commands/"+UUID.randomUUID()),request).andExpect(status().isConflict());
    }


    @Test void moveWithEditUsesEarlierAccessPeriodAndSavesChangesAtomically() throws Exception {
        Account target = accountRepository.saveAndFlush(new Account("Target", new BigDecimal("100"), "", member));
        var opened = json.readTree(shares.open(group.getId(), target.getAccount_id(), UUID.randomUUID(),
            new Open(null, false, false), member).responseBody());
        long targetShare = opened.path("id").longValue();
        Instant earlier = Instant.now().minusSeconds(86_400);
        jdbc.update("UPDATE personal_share_period SET opened_at=? WHERE share_id=?", java.sql.Timestamp.from(earlier), targetShare);
        shares.close(group.getId(), targetShare, UUID.randomUUID(), member);
        long version = shares.list(group.getId(), member).stream().filter(item -> item.id() == targetShare).findFirst().orElseThrow().version();
        shares.open(group.getId(), target.getAccount_id(), UUID.randomUUID(), new Open(version, false, false), member);
        permissions.setPermissions(group.getId(), target.getAccount_id(), owner.getId(), true, false, member);
        personal = accountRepository.findById(personal.getAccount_id()).orElseThrow();
        Entry entry = expense(EntryType.EXPENSE);
        Instant operation = earlier.plusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var date = LocalDateTime.ofInstant(operation, ZoneOffset.ofHours(2));
        String endpoint = root() + "/entries/" + entry.getSyncId();
        mockMvc.perform(get(endpoint + "/move-targets").param("dateTime", operation.toString()).with(user(owner.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$").value(org.hamcrest.Matchers.hasItem(target.getSyncId().toString())));
        var incompatibleDate = operation.minusSeconds(172_800);
        mockMvc.perform(get(endpoint + "/move-target-options").param("dateTime", incompatibleDate.toString())
                .with(user(owner.getUsername())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.accountSyncId == '%s')].availableOnDate", target.getSyncId()).value(false));
        UUID command = UUID.randomUUID();
        String movePath = endpoint + "/move/commands/" + command;
        var rejected = new Move(0L, target.getAccount_id(), null, groupCategory.getDefaultKey(),
            new MoveEdit("Updated", new BigDecimal("17"), date.minusDays(2), "", 120));
        send(owner, post(movePath), rejected).andExpect(status().isConflict());
        balance(personal,"90"); balance(target,"100");
        var accepted = new Move(0L, target.getAccount_id(), null, groupCategory.getDefaultKey(),
            new MoveEdit("Updated", new BigDecimal("17"), date, "", 120));
        send(owner, post(movePath), accepted).andExpect(status().isOk());
        send(owner, post(movePath), accepted).andExpect(status().isOk());
        balance(personal,"100"); balance(target,"83");
        assertEquals("Updated", shares.entryProjection(group.getId(), targetShare, entry.getSyncId(), member).data().path("title").asString());
        assertEquals(date, entryRepository.findBySyncId(entry.getSyncId()).orElseThrow().getDateTime());
    }

    @Test void authorCanReturnExpenseDirectlyToUnsharedPersonalAccount() throws Exception {
        Account privateTarget = accountRepository.saveAndFlush(new Account("Private destination", BigDecimal.ZERO, "", member));
        Category privateCategory = categoryRepository.saveAndFlush(new Category("Private category", EntryType.EXPENSE, member));
        permissions.setPermissions(group.getId(), personal.getAccount_id(), member.getId(), true, false, owner);
        Entry entry = new Entry("Member expense", EntryType.EXPENSE, BigDecimal.TEN, date, "", category, personal, owner);
        entry.recordCreation(member);
        personal.setAmount(new BigDecimal("90"));
        entryRepository.saveAndFlush(entry);

        String endpoint = root() + "/entries/" + entry.getSyncId();
        mockMvc.perform(get(endpoint + "/move-target-options")
                .param("dateTime", date.minusDays(1).toInstant(ZoneOffset.UTC).toString()).with(user(member.getUsername())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.accountSyncId == '%s')].availableOnDate", privateTarget.getSyncId()).value(true));
        var request = new Move(0L, privateTarget.getAccount_id(), privateCategory.getCategory_id(), null,
            new MoveEdit("Member expense", BigDecimal.TEN, date.minusDays(1), "", 0));
        send(member, post(endpoint + "/move/commands/" + UUID.randomUUID()), request).andExpect(status().isOk());

        balance(personal, "100");
        balance(privateTarget, "-10");
        assertEquals(member.getId(), entry.getCreatedBy().getId());
        assertEquals(privateTarget.getAccount_id(), entry.getAccount().getAccount_id());
        assertTrue(shares.entryProjection(group.getId(), share, entry.getSyncId(), owner).deleted());
        String history = mockMvc.perform(get("/api/groups/" + group.getId() + "/financial-history")
            .with(user(owner.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(history.contains("Private destination"));
        assertFalse(history.contains("Private category"));
        assertFalse(history.contains(privateTarget.getSyncId().toString()));
    }
    @Test void privateExpenseCanMoveToAnotherMembersSharedAccount() throws Exception {
        Account source=accountRepository.saveAndFlush(new Account("Not shared",BigDecimal.TEN,"",member));
        Category local=categoryRepository.saveAndFlush(new Category("Local",EntryType.EXPENSE,member));
        Entry entry=new Entry("Personal",EntryType.EXPENSE,BigDecimal.TEN,date,"",local,source,member);
        entry.recordCreation(member);
        entryRepository.saveAndFlush(entry);
        permissions.setPermissions(group.getId(),personal.getAccount_id(),member.getId(),true,false,owner);
        String url=root()+"/entries/"+entry.getSyncId();
        mockMvc.perform(get(url+"/move-target-options").param("dateTime",date.toInstant(ZoneOffset.UTC).toString())
            .with(user(member.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.accountSyncId == '%s')].availableOnDate",personal.getSyncId()).value(true));
        send(member,post(url+"/move/commands/"+UUID.randomUUID()),new Move(0L,personal.getAccount_id(),null,
            groupCategory.getDefaultKey(),new MoveEdit("Corrected",BigDecimal.TEN,date,"",0))).andExpect(status().isOk());
        balance(source,"20"); balance(personal,"90");
    }

    @Test void movingAcrossGroupsRequiresBothPermissions() throws Exception {
        BudgetGroup second=groupRepository.findById(groups.createGroup("Destination",owner).id()).orElseThrow();
        membershipRepository.saveAndFlush(new GroupMembership(second,member));
        Account target=accountRepository.saveAndFlush(new Account("Destination",BigDecimal.TEN,"",owner));
        shares.open(second.getId(),target.getAccount_id(),UUID.randomUUID(),new Open(null,true,true),owner);
        date=LocalDateTime.now(Clock.systemUTC()).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Entry entry=expense(EntryType.EXPENSE);
        String url="/api/groups/"+second.getId()+"/cross-budget/entries/"+entry.getSyncId();
        var request=new Move(0L,target.getAccount_id(),null,groupCategory.getDefaultKey(),
            new MoveEdit("Corrected",BigDecimal.TEN,date,"",0));
        String move=url+"/move/commands/";
        permissions.setPermissions(group.getId(),personal.getAccount_id(),member.getId(),true,true,owner);
        send(member,post(move+UUID.randomUUID()).param("sourceGroupId",group.getId().toString()),request).andExpect(status().isForbidden());
        permissions.setPermissions(second.getId(),target.getAccount_id(),member.getId(),true,true,owner);
        send(member,post(move+UUID.randomUUID()),request).andExpect(status().isForbidden());
        mockMvc.perform(get(url+"/move-target-options").param("sourceGroupId",group.getId().toString())
            .param("dateTime",date.toInstant(ZoneOffset.UTC).toString()).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.accountSyncId == '%s')].availableOnDate",target.getSyncId()).value(true));
        send(member,post(move+UUID.randomUUID()).param("sourceGroupId",group.getId().toString()),request).andExpect(status().isOk());
        balance(personal,"100"); balance(target,"0");
    }
}
