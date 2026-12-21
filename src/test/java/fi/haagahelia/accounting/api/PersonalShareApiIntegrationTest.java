package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PersonalShareApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private AccountSecurityController security;
    @Autowired private org.springframework.security.crypto.password.PasswordEncoder encoder;

    @Test void passwordOnlyDeletionRequiresCorrectPasswordAndExplicitArchiving() throws Exception {
        expense("Shared memory");
        long shareId = open(true).path("id").longValue();
        String password = "correct test password";
        owner.setPassword(encoder.encode(password));
        userRepository.saveAndFlush(owner);
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(owner.getUsername(), null);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        var input = new AccountSecurityController.Input(null,null,password,null,null,null,null,true);
        security.deleteLegacy(auth,input,request);
        entityManager.flush();
        entityManager.clear();
        assertEquals(1,operations(shareId,false).path("totalElements").longValue());
        assertEquals(0,jdbc.queryForObject("select count(*) from account where user_id=?",Integer.class,owner.getId()));
    }

    @Autowired private AccountErasure erasure;
    @Test void exitOptionsRequireOwnerAndRespectDisclosedHistory() throws Exception {
        String url = "/api/groups/" + group.getId() + "/exit-options";
        mockMvc.perform(get(url).with(user(member.getUsername()))).andExpect(status().isForbidden());
        mockMvc.perform(get(url).with(user(owner.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$.canDelete").value(true))
            .andExpect(jsonPath("$.candidates[0].username").value(member.getUsername()));
        expense("Shared memory");
        long id = open(true).path("id").longValue();
        close(id).andExpect(status().isOk());
        mockMvc.perform(get(url).with(user(owner.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$.canDelete").value(false));
    }

    @Test void successorCorrectsRetainedEntry() throws Exception {
        expense("Shared memory");
        long id=open(true).path("id").longValue();
        jdbc.update("INSERT INTO budget_preferences (user_id, version, settings) VALUES (?,1,?::jsonb)",
            owner.getId(),json.writeValueAsString(json.createObjectNode().put("account:"+account.getSyncId()+":color","#446688")));
        group.acceptOwnership(member); entityManager.flush();
        erasure.erase(userRepository.findById(owner.getId()).orElseThrow());
        entityManager.flush(); entityManager.clear();
        assertEquals("#446688",shares.list(group.getId(),member).get(0).color());
        var op=operations(id,false).path("content").get(0);
        assertEquals(true,op.path("data").path("retainedEditable").asBoolean());
        UUID key=UUID.fromString(op.path("syncId").asString());
        long version=op.path("sourceVersion").longValue();
        var choice=categoryRepository.saveAndFlush(new Category("New category",EntryType.EXPENSE,member));
        shares.correct(group.getId(),id,"ENTRY",key,new PersonalShareService.Correction(version,false,LocalDateTime.now(),"Updated",BigDecimal.ONE,null,null,"Edited title",choice.getSyncId()),member);
        var changed=operations(id,false).path("content").get(0).path("data");
        assertEquals("Edited title",changed.path("title").asString());
        assertEquals("New category",changed.path("categoryName").asString());
        assertEquals("Updated",operations(id,false).path("content").get(0).path("data").path("description").asString());
        shares.correct(group.getId(),id,"ENTRY",key,new PersonalShareService.Correction(version+1,true,null,null,null,null,null,null,null),member);
        assertEquals(0,operations(id,false).path("totalElements").longValue());
    }
    @Test void erasureRetainsDisclosedHistory() throws Exception {
        expense("Shared memory");
        long shareId=open(true).path("id").longValue();
        erasure.erase(userRepository.findById(owner.getId()).orElseThrow());
        entityManager.flush(); entityManager.clear();
        assertEquals(1,jdbc.queryForObject("select count(*) from group_disclosed_operation where not deleted and share_id=?",Integer.class,shareId));
        assertEquals(0,jdbc.queryForObject("select count(*) from account where user_id=?",Integer.class,owner.getId()));
        assertEquals(1,operations(shareId,false).path("totalElements").longValue());
    }
    @Autowired private GroupService groups;
    @Autowired private SyncCommandService commands;
    @Autowired private PersonalShareService shares;
    @Autowired private JdbcTemplate jdbc;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;
    @Autowired private JsonMapper json;
    private BudgetGroup group;
    private User member;
    private Account account;
    private Category category;
    private String root() { return "/api/groups/"+group.getId()+"/shared-accounts"; }
    private JsonNode tree(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    private ResultActions open(User actor, Long version, boolean full, boolean confirm, UUID command) throws Exception {
        return mockMvc.perform(post(root()+"/source-accounts/"+account.getAccount_id()+"/commands/"+command)
            .with(user(actor.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(new Open(version,full,confirm))));
    }
    private JsonNode open(boolean full) throws Exception { return tree(open(owner,null,full,full,UUID.randomUUID()).andExpect(status().isOk())); }
    private ResultActions close(long id) throws Exception {
        return mockMvc.perform(post(root()+"/"+id+"/close/commands/"+UUID.randomUUID()).with(user(owner.getUsername())).with(csrf()));
    }
    private JsonNode operations(long id, boolean deleted) throws Exception {
        return tree(mockMvc.perform(get(root()+"/"+id+"/operations").param("includeDeleted",String.valueOf(deleted))
            .with(user(member.getUsername()))).andExpect(status().isOk()));
    }
    private Entry expense(String title) {
        return expense(title, LocalDateTime.now(java.time.Clock.systemUTC()));
    }
    private Entry expense(String title, LocalDateTime date) {
        Entry entry=new Entry(title,EntryType.EXPENSE,BigDecimal.TEN,date,"Original note",category,account,owner);
        entry.recordCreation(owner); return entryRepository.saveAndFlush(entry);
    }
    @BeforeEach void fixture() {
        group=groupRepository.findById(groups.createGroup("Shared personal account",owner).id()).orElseThrow();
        member=createUser("personal_share_member"); membershipRepository.saveAndFlush(new GroupMembership(group,member));
        account=accountRepository.saveAndFlush(new Account("Private balance",new BigDecimal("123.45"),"",owner));
        category=categoryRepository.saveAndFlush(new Category("Private groceries",EntryType.EXPENSE,owner));
    }
    @Test
    void ownerCanArchiveAndRestoreAnOpenAccountWithItsHistoryIntact() throws Exception {
        expense("Retained expense");
        long shareId = open(true).path("id").longValue();
        long version = accountRepository.findById(account.getAccount_id()).orElseThrow().getVersion();

        mockMvc.perform(post("/api/sync/accounts/" + UUID.randomUUID() + "/archive-state")
                .with(user(owner.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of(
                    "syncId", account.getSyncId(), "expectedVersion", version + 1, "archived", true))))
            .andExpect(status().isConflict());

        JsonNode archived = tree(mockMvc.perform(post("/api/sync/accounts/" + UUID.randomUUID() + "/archive-state")
                .with(user(owner.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of(
                    "syncId", account.getSyncId(), "expectedVersion", version, "archived", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.archivedAt").isNotEmpty()));
        mockMvc.perform(get(root()).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].active").value(false));
        assertEquals(1, operations(shareId, false).path("totalElements").longValue());

        mockMvc.perform(post("/api/sync/accounts/" + UUID.randomUUID() + "/archive-state")
                .with(user(owner.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of(
                    "syncId", account.getSyncId(), "expectedVersion", archived.path("version").longValue(), "archived", false))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.archivedAt").isEmpty());
        mockMvc.perform(get(root()).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].active").value(true));
        assertEquals(1, operations(shareId, false).path("totalElements").longValue());
    }

    @Test void groupSeesSharedAccountAndDisclosedCategoryAppearance() throws Exception {
        var settings = json.createObjectNode()
            .put("account:" + account.getSyncId() + ":color", "#335577")
            .put("category:" + category.getSyncId() + ":color", "#446688")
            .put("category:" + category.getSyncId() + ":icon", "groceries");
        jdbc.update("INSERT INTO budget_preferences (user_id, version, settings) VALUES (?, 1, CAST(? AS jsonb))",
            owner.getId(), json.writeValueAsString(settings));
        expense("Earlier expense");
        long shareId = open(true).path("id").longValue();
        mockMvc.perform(get(root()).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].color").value("#335577"));
        JsonNode projected = operations(shareId, false).path("content").get(0).path("data");
        assertEquals("groceries", projected.path("categoryIconKey").asString());
        assertEquals("#446688", projected.path("categoryColor").asString());
        mockMvc.perform(get(root() + "/" + shareId + "/entry-categories").with(user(member.getUsername())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.name == 'Private groceries')].color").value(org.hamcrest.Matchers.contains("#446688")))
            .andExpect(jsonPath("$[?(@.name == 'Private groceries')].iconKey").value(org.hamcrest.Matchers.contains("groceries")));
    }

    @Test void hiddenBalanceIsWithheldFromAnotherMemberAcrossAccountReads() throws Exception {
        long shareId = open(false).path("id").longValue();
        String path = root() + "/" + shareId + "/balance-visibility";
        mockMvc.perform(put(path).with(user(member.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"visible\":false}"))
            .andExpect(status().isForbidden());
        mockMvc.perform(put(path).with(user(owner.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"visible\":false}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.showBalance").value(false));
        mockMvc.perform(get(root()).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].balanceVisible").value(false))
            .andExpect(jsonPath("$[0].balance").isEmpty());
        mockMvc.perform(get(root()).with(user(owner.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].balance").value(123.45));
        mockMvc.perform(get("/api/groups/" + group.getId() + "/accounts").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].amount").isEmpty());
        mockMvc.perform(get("/api/groups/" + group.getId() + "/budget-snapshot").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.shares[0].account.balance").isEmpty());
    }

    @Test void accountCanBeSharedWithItsBalanceHiddenFromTheStart() throws Exception {
        mockMvc.perform(post(root()+"/source-accounts/"+account.getAccount_id()+"/commands/"+UUID.randomUUID())
            .with(user(owner.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(new Open(null, false, false, false))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.showBalance").value(false));
        mockMvc.perform(get(root()).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].balance").isEmpty());
    }

    @Test void viewerDisplayIsPrivateAndAnOldDeviceCannotOverwriteItsServerValue() throws Exception {
        long shareId = open(false).path("id").longValue();
        String path = root() + "/" + shareId + "/viewer-display";
        String hideAndArchive = json.writeValueAsString(java.util.Map.of("hidden", true, "archived", true));
        mockMvc.perform(put(path).with(user(member.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(hideAndArchive))
            .andExpect(status().isOk()).andExpect(jsonPath("$.hidden").value(true))
            .andExpect(jsonPath("$.archivedAt").isNotEmpty());

        mockMvc.perform(get("/api/groups/" + group.getId() + "/budget-snapshot").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.shares[0].account.display.hidden").value(true));
        mockMvc.perform(get(root()).with(user(owner.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].display").isEmpty());
        mockMvc.perform(put(path).with(user(owner.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(hideAndArchive))
            .andExpect(status().isForbidden());

        String restore = json.writeValueAsString(java.util.Map.of("hidden", false, "archived", false));
        mockMvc.perform(put(path).with(user(member.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(restore))
            .andExpect(status().isOk()).andExpect(jsonPath("$.hidden").value(false)).andExpect(jsonPath("$.archivedAt").isEmpty());
        String oldDevice = json.writeValueAsString(java.util.Map.of("hidden", true, "archived", true, "importLocal", true));
        mockMvc.perform(put(path).with(user(member.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(oldDevice))
            .andExpect(status().isOk()).andExpect(jsonPath("$.hidden").value(false)).andExpect(jsonPath("$.archivedAt").isEmpty());
        close(shareId).andExpect(status().isOk());
        mockMvc.perform(put(path).with(user(member.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(hideAndArchive))
            .andExpect(status().isForbidden());
    }

    @Test void firstDisclosureRequiresBothDatesInsideAccess() throws Exception {
        expense("Before access"); long id=open(false).path("id").longValue();
        expense("Backdated", LocalDateTime.of(1999,1,1,10,0));
        expense("Inside access");
        JsonNode rows=operations(id,false); assertEquals(1,rows.path("totalElements").longValue());
        assertEquals("Inside access",rows.path("content").get(0).path("data").path("title").asString());
        mockMvc.perform(get("/api/groups/"+group.getId()+"/accounts/"+account.getAccount_id()+"/entries").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
    }
    @Test void disclosureRequiresConfirmationAndCannotBeRetracted() throws Exception {
        expense("Earlier history"); open(owner,null,true,false,UUID.randomUUID()).andExpect(status().isBadRequest());
        JsonNode share=open(true); long id=share.path("id").longValue(); assertEquals(1,operations(id,false).path("totalElements").longValue());
        open(owner,share.path("version").longValue(),false,false,UUID.randomUUID()).andExpect(status().isConflict());
    }
    @Test void closedShareRetainsHistoryButNeverCurrentBalanceOrLaterEdits() throws Exception {
        long id=open(false).path("id").longValue(); Entry entry=expense("Disclosed title"); close(id).andExpect(status().isOk()).andExpect(jsonPath("$.balance").doesNotExist());
        entry=entryRepository.findById(entry.getId()).orElseThrow(); entry.setTitle("Secret later title"); entryRepository.flush(); account=accountRepository.findById(account.getAccount_id()).orElseThrow(); account.setAmount(new BigDecimal("999999")); accountRepository.flush();
        mockMvc.perform(get(root()).with(user(member.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].balanceVisible").value(false)).andExpect(jsonPath("$[0].balance").doesNotExist());
        assertEquals("Disclosed title",operations(id,false).path("content").get(0).path("data").path("title").asString());
        String audit=mockMvc.perform(get("/api/groups/"+group.getId()+"/metadata-history").with(user(member.getUsername()))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(audit.contains("123.45")); assertFalse(audit.contains("999999")); assertFalse(audit.contains("\"balance\":"));
    }
    @Test void reopenKeepsHistoryExcludesGapCreationsAndDoesNotImportGapFields() throws Exception {
        long id=open(false).path("id").longValue(); Entry entry=expense("Public title"); close(id).andExpect(status().isOk());
        expense("Created in gap"); entry=entryRepository.findById(entry.getId()).orElseThrow(); entry.setTitle("Private gap title"); entryRepository.flush();
        long version=shares.list(group.getId(),owner).get(0).version(); open(owner,version,false,false,UUID.randomUUID()).andExpect(status().isOk());
        entry=entryRepository.findById(entry.getId()).orElseThrow(); entry.setDescription("New public note"); entryRepository.flush(); expense("New period");
        JsonNode rows=operations(id,false); assertEquals(2,rows.path("totalElements").longValue());
        String text=rows.toString(); assertTrue(text.contains("Public title")); assertTrue(text.contains("New public note"));
        assertFalse(text.contains("Private gap title")); assertFalse(text.contains("Created in gap"));
    }
    @Test void onlyPersonalOwnerCanManageAccessAndNonMembersCannotRead() throws Exception {
        open(member,null,false,false,UUID.randomUUID()).andExpect(status().isForbidden());
        long id=open(false).path("id").longValue();
        mockMvc.perform(post(root()+"/"+id+"/close/commands/"+UUID.randomUUID()).with(user(member.getUsername())).with(csrf())).andExpect(status().isForbidden());
        User outsider=createUser("personal_share_outsider"); mockMvc.perform(get(root()).with(user(outsider.getUsername()))).andExpect(status().isForbidden());
        mockMvc.perform(get(root()+"/"+id+"/operations").with(user(outsider.getUsername()))).andExpect(status().isForbidden());
    }
    @Test void openingIsIdempotentAndStaleReopenIsRejected() throws Exception {
        UUID command=UUID.randomUUID(); JsonNode first=tree(open(owner,null,false,false,command).andExpect(status().isOk()));
        assertEquals(first,tree(open(owner,null,false,false,command).andExpect(status().isOk())));
        long id=first.path("id").longValue(); close(id).andExpect(status().isOk());
        open(owner,first.path("version").longValue(),false,false,UUID.randomUUID()).andExpect(status().isConflict());
        mockMvc.perform(put("/api/groups/"+group.getId()+"/accounts/"+account.getAccount_id()).with(user(owner.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"permission\":\"READ\"}")).andExpect(status().isConflict());
    }
    @Test void oneSidedTransferNeverExposesHiddenEndpointOrForeignAmount() throws Exception {
        long id=open(false).path("id").longValue(); Account hidden=accountRepository.saveAndFlush(new Account("Secret other bank",new BigDecimal("87654"),"",owner));
        Transfer transfer=new Transfer(account,hidden,new BigDecimal("12.34"),"Visible transfer"); transfer.setTargetAmount(new BigDecimal("9876.54")); transfer.recordCreation(owner); transferRepository.saveAndFlush(transfer);
        JsonNode data=operations(id,false).path("content").get(0).path("data"); assertEquals("OUTGOING",data.path("direction").asString());
        assertEquals(new BigDecimal("12.34"),data.path("amount").decimalValue());
        String text=data.toString(); assertFalse(text.contains(hidden.getSyncId().toString())); assertFalse(text.contains("Secret other bank"));
        assertFalse(text.contains("9876.54")); assertFalse(text.contains("87654")); assertFalse(text.contains("fromAccount")); assertFalse(text.contains("toAccount"));
    }
    @Test void privateSyncWithoutEventTimeIsWithheldRatherThanPublishedAtReceiptTime() throws Exception {
        long id=open(false).path("id").longValue(); jdbc.queryForObject("SELECT set_config('app.private_sync','true',true)",String.class);
        expense("Untimed legacy sync"); jdbc.queryForObject("SELECT set_config('app.private_sync','',true)",String.class);
        assertEquals(0,operations(id,false).path("totalElements").longValue());
        long version=shares.list(group.getId(),owner).get(0).version(); open(owner,version,true,true,UUID.randomUUID()).andExpect(status().isOk());
        assertEquals(1,operations(id,false).path("totalElements").longValue());
    }
    @Test void deletionIsRetainedAsTombstoneAndPreventsGroupDeletion() throws Exception {
        long id=open(false).path("id").longValue(); Entry entry=expense("Retain deletion"); entryRepository.delete(entry); entryRepository.flush();
        assertEquals(0,operations(id,false).path("totalElements").longValue()); assertTrue(operations(id,true).path("content").get(0).path("deleted").asBoolean());
        mockMvc.perform(delete("/api/groups/"+group.getId()).with(user(owner.getUsername())).with(csrf())).andExpect(status().isConflict());
    }
    @Test void departureClosesOnlyThisGroupAndRetainsHistoryForNewMembers() throws Exception {
        long id=open(false).path("id").longValue(); expense("Retained after departure");
        BudgetGroup second=groupRepository.findById(groups.createGroup("Second",member).id()).orElseThrow(); membershipRepository.saveAndFlush(new GroupMembership(second,owner));
        shares.open(second.getId(),account.getAccount_id(),UUID.randomUUID(),new Open(null,false,false),owner);
        jdbc.update("DELETE FROM group_membership WHERE group_id=? AND user_id=?",group.getId(),owner.getId());
        assertFalse(shares.list(group.getId(),member).get(0).active()); assertTrue(shares.list(second.getId(),member).get(0).active());
        User newcomer=createUser("new_share_reader"); membershipRepository.saveAndFlush(new GroupMembership(group,newcomer));
        mockMvc.perform(get(root()+"/"+id+"/operations").with(user(newcomer.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        close(id).andExpect(status().isOk());
    }
    @Test void defaultCategoryUsesGroupNameWhileCustomNameIsFrozenAfterClosure() throws Exception {
        Category template=categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==EntryType.EXPENSE).findFirst().orElseThrow();
        category=categoryRepository.saveAndFlush(Category.fromTemplate("Private default rename",EntryType.EXPENSE,owner,template.getDefaultKey())); long id=open(false).path("id").longValue(); expense("Mapped default");
        JsonNode data=operations(id,false).path("content").get(0).path("data"); assertEquals(template.getName(),data.path("categoryName").asString());
        assertFalse(data.has("categoryOwnerUsername"));
        assertEquals(template.getSyncId().toString(),data.path("categorySyncId").asString());
        Category custom=categoryRepository.saveAndFlush(new Category("Custom source",EntryType.EXPENSE,owner)); category=custom; expense("Custom category"); close(id).andExpect(status().isOk());
        custom.setName("Secret new category name"); categoryRepository.flush(); String text=operations(id,false).toString();
        assertTrue(text.contains("Custom source")); assertFalse(text.contains("Secret new category name")); assertTrue(text.contains(owner.getUsername()));
        assertEquals(38,categoryRepository.findGroupCategories(group.getId()).size());
    }
    @Test void emptySharingDoesNotPreventDeletingUnusedGroup() throws Exception {
        open(false); mockMvc.perform(delete("/api/groups/"+group.getId()).with(user(owner.getUsername())).with(csrf())).andExpect(status().isNoContent());
    }
    @Test void commandFlushKeepsLegacySyncUntimedUntilCommitBoundary() throws Exception {
        long id=open(false).path("id").longValue();
        UUID syncId=UUID.randomUUID();
        commands.execute(owner.getId(),UUID.randomUUID(),"CREATE_ENTRY",syncId,201,()-> {
            Entry entry=new Entry("Deferred flush",EntryType.EXPENSE,BigDecimal.ONE,LocalDateTime.now(),"",category,account,owner);
            entry.assignSyncId(syncId); entryRepository.save(entry); entry.setDescription("Dirty after identity insert");
            return entry.getSyncId();
        });
        assertEquals(0,operations(id,false).path("totalElements").longValue());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM personal_event WHERE sync_id=? AND occurred_at IS NOT NULL",Integer.class,syncId));
        expense("Ordinary online creation"); assertEquals(1,operations(id,false).path("totalElements").longValue());
    }
    @Test void fullRevealOnReopenPublishesGapHistoryAndLatestDisclosedValues() throws Exception {
        long id=open(false).path("id").longValue(); Entry first=expense("Before close"); close(id).andExpect(status().isOk());
        first=entryRepository.findById(first.getId()).orElseThrow(); first.setTitle("Latest after gap"); entryRepository.flush(); expense("Gap creation");
        long version=shares.list(group.getId(),owner).get(0).version(); open(owner,version,true,true,UUID.randomUUID()).andExpect(status().isOk());
        JsonNode rows=operations(id,false); assertEquals(2,rows.path("totalElements").longValue()); assertTrue(rows.toString().contains("Latest after gap"));
    }
    @Test void fullRevealTracksAnOperationMovedOutBeforeItsLatestEdit() throws Exception {
        Entry moved=expense("Originally here"); Account other=accountRepository.saveAndFlush(new Account("Another personal account",BigDecimal.ZERO,"",owner));
        moved.setAccount(other); entryRepository.flush(); moved.setTitle("Later on other account"); entryRepository.flush();
        long id=open(true).path("id").longValue(); assertEquals(0,operations(id,false).path("totalElements").longValue());
        JsonNode rows=operations(id,true); assertEquals(1,rows.path("totalElements").longValue()); assertTrue(rows.path("content").get(0).path("deleted").asBoolean());
        assertFalse(rows.toString().contains("Later on other account"));
    }
    @Test void mappedDefaultCategoryCannotBeDeletedWhileUsedByDisclosedHistory() throws Exception {
        Category template=categoryRepository.findGroupCategories(group.getId()).stream().filter(c->c.getType()==EntryType.EXPENSE).findFirst().orElseThrow();
        category=categoryRepository.saveAndFlush(Category.fromTemplate("Private default",EntryType.EXPENSE,owner,template.getDefaultKey()));
        open(false); expense("Mapped category use");
        mockMvc.perform(post("/api/groups/"+group.getId()+"/owned-categories/"+template.getCategory_id()+"/delete/commands/"+UUID.randomUUID())
            .with(user(owner.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"expectedVersion\":"+template.getVersion()+"}")).andExpect(status().isConflict());
    }

    @Test void deletedEmptySourceRetainsShareAndRestoredIdentifierCanBeReopenedAndClosed() throws Exception {
        JsonNode first=open(false); long id=first.path("id").longValue(); UUID syncId=account.getSyncId();
        entityManager.clear();
        mockMvc.perform(delete("/api/accounts/"+account.getAccount_id()).with(user(owner.getUsername())).with(csrf()))
            .andExpect(status().isNoContent());
        accountRepository.flush();
        assertFalse(shares.list(group.getId(),owner).get(0).active());
        assertNull(shares.list(group.getId(),owner).get(0).balance());
        Account restored=new Account("Restored source",BigDecimal.ONE,"",owner); restored.assignSyncId(syncId);
        account=accountRepository.saveAndFlush(restored);
        long version=shares.list(group.getId(),owner).get(0).version();
        open(owner,version,false,false,UUID.randomUUID()).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
            .andExpect(jsonPath("$.accountId").value(account.getAccount_id()));
        close(id).andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));
        assertEquals(0,accessRepository.count());
    }

}
