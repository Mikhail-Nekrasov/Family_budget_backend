package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import fi.haagahelia.accounting.api.dto.SharedEntryDtos.Write;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.DeleteWrite;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SharedEntryApiWriteIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private PersonalShareService shares;
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private JsonMapper json;
    @Autowired private JdbcTemplate jdbc;
    private BudgetGroup group;
    private User manager;
    private User member;
    private Account account;
    private Category secret;
    private long share;
    private String expenseKey;
    private String incomeKey;
    private LocalDateTime date;
    private String root() { return "/api/groups/"+group.getId()+"/shared-accounts/"+share; }
    private ResultActions send(User actor,MockHttpServletRequestBuilder request,Object body) throws Exception {
        return mockMvc.perform(request.with(user(actor.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
    private JsonNode tree(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    private Write write(UUID id,Long version,String title,EntryType type,String note) {
        return new Write(id,version,title,type,BigDecimal.TEN,date,note,null,type==EntryType.EXPENSE?expenseKey:incomeKey);
    }
    private ResultActions create(User actor,UUID command,Write request) throws Exception { return send(actor,post(root()+"/entries/commands/"+command),request); }
    private ResultActions edit(User actor,UUID id,Write request) throws Exception { return send(actor,put(root()+"/entries/"+id+"/commands/"+UUID.randomUUID()),request); }
    private ResultActions delete(User actor,UUID id,long version) throws Exception { return send(actor,post(root()+"/entries/"+id+"/delete/commands/"+UUID.randomUUID()),new DeleteWrite(version)); }
    private void grant(User actor,boolean own,boolean others) { permissions.setPermissions(group.getId(),account.getAccount_id(),actor.getId(),own,others,owner); }
    private BigDecimal balance() { return accountRepository.findById(account.getAccount_id()).orElseThrow().getAmount(); }
    private JsonNode projection(UUID id) { return json.valueToTree(shares.entryProjection(group.getId(),share,id,member)); }
    private Entry ownerEntry(String title,Category category) {
        Entry entry=new Entry(title,EntryType.EXPENSE,BigDecimal.TEN,date,"Owner note",category,account,owner); entry.recordCreation(owner); entry.setLastEditedBy(owner);
        account.setAmount(account.getAmount().subtract(BigDecimal.TEN)); return entryRepository.saveAndFlush(entry);
    }
    @BeforeEach void fixture() {
        manager=createUser("shared_write_manager"); member=createUser("shared_writer");
        group=groupRepository.findById(groups.createGroup("Shared entry writes",manager).id()).orElseThrow();
        membershipRepository.save(new GroupMembership(group,owner)); membershipRepository.saveAndFlush(new GroupMembership(group,member));
        account=accountRepository.saveAndFlush(new Account("Owner cash",new BigDecimal("100"),"",owner));
        secret=categoryRepository.saveAndFlush(new Category("Secret owner category",EntryType.EXPENSE,owner));
        expenseKey=categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==EntryType.EXPENSE).findFirst().orElseThrow().getDefaultKey();
        incomeKey=categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==EntryType.INCOME).findFirst().orElseThrow().getDefaultKey();
        share=json.readTree(shares.open(group.getId(),account.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
        date = LocalDateTime.now(java.time.Clock.systemUTC());
    }
    @ParameterizedTest @EnumSource(EntryType.class)
    void participantCreatesEditsAndDeletesOwnEntriesWithoutBecomingAccountOwner(EntryType type) throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID();
        create(member,UUID.randomUUID(),write(id,null,"New entry",type,"Initial")).andExpect(status().isCreated()).andExpect(jsonPath("$.data.createdByUserId").value(member.getId()));
        Entry stored=entryRepository.findOwnedBySyncId(id,owner).orElseThrow(); assertEquals(owner.getId(),stored.getUser().getId()); assertEquals(member.getId(),stored.getCreatedBy().getId());
        edit(member,id,write(id,0L,"Edited",type,"Updated")).andExpect(status().isOk()).andExpect(jsonPath("$.data.title").value("Edited"));
        delete(member,id,1).andExpect(status().isOk()); assertEquals(0,balance().compareTo(new BigDecimal("100")));
        assertTrue(entryRepository.findOwnedBySyncId(id,owner).isEmpty());
    }
    @Test void readOnlyDefaultAndGroupOwnershipDoNotGiveWriteAccessToPersonalAccount() throws Exception {
        UUID id=UUID.randomUUID(); create(member,UUID.randomUUID(),write(id,null,"Denied",EntryType.EXPENSE,"")).andExpect(status().isForbidden());
        create(manager,UUID.randomUUID(),write(id,null,"Denied",EntryType.EXPENSE,"")).andExpect(status().isForbidden());
        assertEquals(0,entryRepository.count()); assertEquals(0,balance().compareTo(new BigDecimal("100")));
    }
    @Test void ownPermissionCannotChangeAnotherAuthorButOtherPermissionCan() throws Exception {
        Entry entry=ownerEntry("Owner entry",secret); grant(member,true,false);
        edit(member,entry.getSyncId(),write(entry.getSyncId(),0L,"Denied",EntryType.EXPENSE,"Owner note")).andExpect(status().isForbidden());
        delete(member,entry.getSyncId(),0).andExpect(status().isForbidden());
        grant(member,false,true);
        edit(member,entry.getSyncId(),write(entry.getSyncId(),0L,"Allowed",EntryType.EXPENSE,"Owner note")).andExpect(status().isOk());
        assertEquals(owner.getId(),entryRepository.findOwnedBySyncId(entry.getSyncId(),owner).orElseThrow().getCreatedBy().getId());
        create(member,UUID.randomUUID(),write(UUID.randomUUID(),null,"Cannot create",EntryType.EXPENSE,"")).andExpect(status().isForbidden());
    }
    @Test void pickerDoesNotExposeHiddenCustomCategoriesAndTheyCannotBeGuessedById() throws Exception {
        grant(member,true,false);
        String picker=mockMvc.perform(get(root()+"/entry-categories").with(user(member.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(picker.contains("Secret owner category"));
        Write guessed=new Write(UUID.randomUUID(),null,"Guess",EntryType.EXPENSE,BigDecimal.TEN,date,"",secret.getCategory_id(),null);
        create(member,UUID.randomUUID(),guessed).andExpect(status().isForbidden());
        String ownerPicker=mockMvc.perform(get(root()+"/entry-categories").with(user(owner.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(ownerPicker.contains("Secret owner category"));
    }
    @Test void disclosedCustomCategoryCanBeUsedOnlyForThisSharedAccount() throws Exception {
        ownerEntry("Public custom category",secret); grant(member,true,false);
        Write request=new Write(UUID.randomUUID(),null,"Using custom",EntryType.EXPENSE,BigDecimal.TEN,date,"",secret.getCategory_id(),null);
        create(member,UUID.randomUUID(),request).andExpect(status().isCreated());
        Account second=accountRepository.saveAndFlush(new Account("Another shared account",BigDecimal.ZERO,"",owner));
        long secondShare=json.readTree(shares.open(group.getId(),second.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
        permissions.setPermissions(group.getId(),second.getAccount_id(),member.getId(),true,false,owner);
        send(member,post("/api/groups/"+group.getId()+"/shared-accounts/"+secondShare+"/entries/commands/"+UUID.randomUUID()),
            new Write(UUID.randomUUID(),null,"Not disclosed here",EntryType.EXPENSE,BigDecimal.TEN,date,"",secret.getCategory_id(),null)).andExpect(status().isForbidden());
    }
    @Test void hiddenHistoricalEntryCannotBeEditedEvenWithOtherOperationsPermission() throws Exception {
        shares.close(group.getId(),share,UUID.randomUUID(),owner); account=accountRepository.findById(account.getAccount_id()).orElseThrow();
        Entry hidden=ownerEntry("Hidden history",secret);
        long version=shares.list(group.getId(),owner).get(0).version(); shares.open(group.getId(),account.getAccount_id(),UUID.randomUUID(),new Open(version,false,false),owner);
        grant(member,true,true);
        edit(member,hidden.getSyncId(),write(hidden.getSyncId(),0L,"Guess",EntryType.EXPENSE,"")).andExpect(status().isNotFound());
        delete(member,hidden.getSyncId(),0).andExpect(status().isNotFound());
    }
    @Test void commandRetryMovesMoneyOnceAndRechecksPermissionsBeforeReturningReceipt() throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID(),command=UUID.randomUUID(); Write request=write(id,null,"Retry",EntryType.EXPENSE,"");
        JsonNode first=tree(create(member,command,request).andExpect(status().isCreated())); assertEquals(first,tree(create(member,command,request).andExpect(status().isCreated())));
        assertEquals(0,balance().compareTo(new BigDecimal("90")));
        grant(member,false,false); create(member,command,request).andExpect(status().isForbidden());
    }
    @Test void staleEditConflictsAndStaleDeletePreservesChangedEntry() throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID(); create(member,UUID.randomUUID(),write(id,null,"First",EntryType.EXPENSE,"")).andExpect(status().isCreated());
        edit(member,id,write(id,0L,"Second",EntryType.EXPENSE,"")).andExpect(status().isOk());
        edit(member,id,write(id,0L,"Stale",EntryType.EXPENSE,"")).andExpect(status().isConflict()).andExpect(jsonPath("$.serverVersion.data.title").value("Second"));
        delete(member,id,0).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(false));
        assertTrue(entryRepository.findOwnedBySyncId(id,owner).isPresent());
    }
    @Test void closingSharingImmediatelyBlocksNewWritesAndOldReceiptReplay() throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID(),command=UUID.randomUUID(); Write request=write(id,null,"Before close",EntryType.EXPENSE,"");
        create(member,command,request).andExpect(status().isCreated()); shares.close(group.getId(),share,UUID.randomUUID(),owner);
        create(member,command,request).andExpect(status().isForbidden()); edit(member,id,write(id,0L,"Blocked",EntryType.EXPENSE,"")).andExpect(status().isForbidden());
    }
    @Test void privateContextCannotBeUsedByParticipantToBypassGroupChecks() throws Exception {
        grant(member,true,true); UUID id=UUID.randomUUID(); create(member,UUID.randomUUID(),write(id,null,"Group entry",EntryType.EXPENSE,"")).andExpect(status().isCreated());
        long databaseId=entryRepository.findOwnedBySyncId(id,owner).orElseThrow().getId();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/entries/"+databaseId).with(user(member.getUsername())).with(csrf())).andExpect(status().isForbidden());
    }
    @Test void journalAndConflictResponsesNeverExposeBalanceOrHiddenSourceFields() throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID(); create(member,UUID.randomUUID(),write(id,null,"Public",EntryType.EXPENSE,"Public note")).andExpect(status().isCreated());
        shares.close(group.getId(),share,UUID.randomUUID(),owner);
        Entry source=entryRepository.findOwnedBySyncId(id,owner).orElseThrow(); source.setTitle("Secret gap title"); entryRepository.flush();
        long version=shares.list(group.getId(),owner).get(0).version(); shares.open(group.getId(),account.getAccount_id(),UUID.randomUUID(),new Open(version,false,false),owner); grant(member,true,false);
        edit(member,id,write(id,0L,"Public",EntryType.EXPENSE,"New visible note")).andExpect(status().isOk());
        assertEquals("Secret gap title",entryRepository.findOwnedBySyncId(id,owner).orElseThrow().getTitle());
        String view=projection(id).toString(); assertTrue(view.contains("New visible note")); assertFalse(view.contains("Secret gap title"));
        String journal=mockMvc.perform(get("/api/groups/"+group.getId()+"/financial-history").with(user(member.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(journal.contains("Secret gap title")); assertFalse(journal.contains("\"balance\":")); assertTrue(journal.contains(member.getUsername()));
    }
    @Test void editCanRestoreConcurrentDeletionPreservingOriginalAuthorAndMoney() throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID(); create(member,UUID.randomUUID(),write(id,null,"Original",EntryType.EXPENSE,"Original note")).andExpect(status().isCreated());
        Entry original=entryRepository.findOwnedBySyncId(id,owner).orElseThrow(); var recorded=original.getRecordedAt();
        delete(member,id,0).andExpect(status().isOk());
        edit(member,id,write(id,0L,"Restored edit",EntryType.EXPENSE,"Original note")).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(false));
        Entry restored=entryRepository.findOwnedBySyncId(id,owner).orElseThrow(); assertEquals(member.getId(),restored.getCreatedBy().getId()); assertEquals(recorded,restored.getRecordedAt());
        assertEquals(0,balance().compareTo(new BigDecimal("90")));
    }
    @Test void permissionsDoNotCombineAcrossGroups() throws Exception {
        grant(member,true,true); BudgetGroup second=groupRepository.findById(groups.createGroup("Second",manager).id()).orElseThrow();
        membershipRepository.save(new GroupMembership(second,owner)); membershipRepository.saveAndFlush(new GroupMembership(second,member));
        long otherShare=json.readTree(shares.open(second.getId(),account.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner).responseBody()).path("id").longValue();
        send(member,post("/api/groups/"+second.getId()+"/shared-accounts/"+otherShare+"/entries/commands/"+UUID.randomUUID()),write(UUID.randomUUID(),null,"Not allowed",EntryType.EXPENSE,"")).andExpect(status().isForbidden());
    }
    @Test void restoringSourceSnapshotDoesNotPublishPrivateGapFields() throws Exception {
        grant(member,true,false); UUID id=UUID.randomUUID(); create(member,UUID.randomUUID(),write(id,null,"Public title",EntryType.EXPENSE,"First note")).andExpect(status().isCreated());
        shares.close(group.getId(),share,UUID.randomUUID(),owner);
        Entry source=entryRepository.findOwnedBySyncId(id,owner).orElseThrow(); source.setTitle("Secret from gap"); entryRepository.flush();
        long version=shares.list(group.getId(),owner).get(0).version(); shares.open(group.getId(),account.getAccount_id(),UUID.randomUUID(),new Open(version,false,false),owner); grant(member,true,false);
        edit(member,id,write(id,0L,"Public title",EntryType.EXPENSE,"Second note")).andExpect(status().isOk());
        long entryVersion=entryRepository.findOwnedBySyncId(id,owner).orElseThrow().getVersion();
        delete(member,id,entryVersion).andExpect(status().isOk());
        edit(member,id,write(id,entryVersion,"Public title",EntryType.EXPENSE,"Restored note")).andExpect(status().isOk());
        assertEquals("Secret from gap",entryRepository.findOwnedBySyncId(id,owner).orElseThrow().getTitle());
        assertFalse(projection(id).toString().contains("Secret from gap")); assertTrue(projection(id).toString().contains("Restored note"));
    }

}
