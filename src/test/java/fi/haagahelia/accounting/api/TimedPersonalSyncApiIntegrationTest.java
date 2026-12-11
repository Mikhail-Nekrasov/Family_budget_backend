package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class TimedPersonalSyncApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    @Autowired private PersonalShareService shares;
    @Autowired private GroupService groups;
    private BudgetGroup group;
    private User member;
    private Account account;
    private Account other;
    private Category category;
    private long share;
    private static final Instant START=Instant.parse("2026-01-01T12:00:00Z");
    private static final Instant END=START.plusSeconds(3600);
    private static final Instant CREATED=START.plusSeconds(600);
    private static final LocalDateTime EDITABLE_DATE=LocalDateTime.ofInstant(CREATED,ZoneOffset.UTC);
    private ResultActions send(User actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mockMvc.perform(request.with(user(actor.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
    private JsonNode tree(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    private <T> TimedPersonalSyncRequest<T> timed(T request, Instant created, Instant occurred) {
        return new TimedPersonalSyncRequest<>(request,new EventTime(created,occurred));
    }
    private SyncCreateEntryRequest create(UUID id, String title) {
        return new SyncCreateEntryRequest(id,title,EntryType.EXPENSE,BigDecimal.TEN,EDITABLE_DATE,"Initial note",account.getSyncId(),category.getSyncId());
    }
    private SyncUpdateEntryRequest edit(UUID id, long version, String title, String note) {
        return new SyncUpdateEntryRequest(id,version,title,EntryType.EXPENSE,BigDecimal.TEN,EDITABLE_DATE,note,account.getSyncId(),category.getSyncId());
    }
    private JsonNode operations(boolean deleted) throws Exception {
        return tree(mockMvc.perform(get("/api/groups/"+group.getId()+"/shared-accounts/"+share+"/operations")
            .param("includeDeleted",String.valueOf(deleted)).with(user(member.getUsername()))).andExpect(status().isOk()));
    }
    private void close() {
        shares.close(group.getId(),share,UUID.randomUUID(),owner);
        jdbc.update("UPDATE personal_share_period SET closed_at=? WHERE share_id=? AND closed_at IS NOT NULL",Timestamp.from(END),share);
    }
    @BeforeEach void fixture() {
        group=groupRepository.findById(groups.createGroup("Timed events",owner).id()).orElseThrow();
        member=createUser("timed_reader"); membershipRepository.saveAndFlush(new GroupMembership(group,member));
        account=accountRepository.saveAndFlush(new Account("Personal",new BigDecimal("100"),"",owner));
        other=accountRepository.saveAndFlush(new Account("Hidden destination",BigDecimal.ZERO,"",owner));
        category=categoryRepository.saveAndFlush(new Category("Food",EntryType.EXPENSE,owner));
        var command=shares.open(group.getId(),account.getAccount_id(),UUID.randomUUID(),new PersonalShareDtos.Open(null,false,false),owner);
        share=json.readTree(command.responseBody()).path("id").longValue();
        jdbc.update("UPDATE personal_share_period SET opened_at=? WHERE share_id=?",Timestamp.from(START),share);
    }
    private ResultActions financialHistory(User actor) throws Exception {
        return mockMvc.perform(get("/api/groups/" + group.getId() + "/financial-history")
            .with(user(actor.getUsername())));
    }

    @Test
    void journalRecordsDisclosedLateChangesOnlyOnceAndUsesEventTime() throws Exception {
        close();
        UUID id = UUID.randomUUID();
        String createPath = "/api/sync/timed/entries/" + UUID.randomUUID();
        var creation = timed(create(id, "Shared title"), CREATED, CREATED);
        send(owner, post(createPath), creation).andExpect(status().isCreated());
        send(owner, post(createPath), creation).andExpect(status().isCreated());
        Instant changed = CREATED.plusSeconds(60);
        send(owner, put("/api/sync/timed/entries/" + UUID.randomUUID()),
            timed(edit(id, 0, "Shared edit", "Visible note"), CREATED, changed)).andExpect(status().isOk());
        send(owner, put("/api/sync/timed/entries/" + UUID.randomUUID()),
            timed(edit(id, 1, "Private title", "Private note"), CREATED, END.plusSeconds(1))).andExpect(status().isOk());
        send(owner, post("/api/sync/timed/entries/" + UUID.randomUUID() + "/delete"),
            timed(new SyncDeleteEntryRequest(id, 2L), CREATED, changed.plusSeconds(1))).andExpect(status().isOk());

        String history = financialHistory(member)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(3))
            .andExpect(jsonPath("$.content[0].action").value("DISCLOSED_ENTRY_DELETE"))
            .andExpect(jsonPath("$.content[0].afterState.deleted").value(true))
            .andExpect(jsonPath("$.content[1].occurredAt").value(changed.toString()))
            .andExpect(jsonPath("$.content[1].beforeState.title").value("Shared title"))
            .andExpect(jsonPath("$.content[1].afterState.title").value("Shared edit"))
            .andExpect(jsonPath("$.content[2].actorId").value(owner.getId()))
            .andReturn().getResponse().getContentAsString();
        assertFalse(history.contains("Private title"));
        assertFalse(history.contains("Private note"));
        financialHistory(createUser("history_outsider")).andExpect(status().isForbidden());
    }

    @Test
    void transferJournalContainsOnlyTheDisclosedSide() throws Exception {
        other.setCurrencyCode("USD");
        accountRepository.saveAndFlush(other);
        close();
        var transfer = new SyncCreateTransferRequest(UUID.randomUUID(), account.getSyncId(), other.getSyncId(),
            BigDecimal.TEN, EDITABLE_DATE, "Transfer note", new BigDecimal("17"));
        send(owner, post("/api/sync/timed/transfers/" + UUID.randomUUID()), timed(transfer, CREATED, CREATED))
            .andExpect(status().isCreated());
        String history = financialHistory(member)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.content[0].action").value("DISCLOSED_TRANSFER_CREATE"))
            .andExpect(jsonPath("$.content[0].afterState.direction").value("OUTGOING"))
            .andExpect(jsonPath("$.content[0].afterState.amount").value(10))
            .andExpect(jsonPath("$.content[0].afterState.currencyCode").value("EUR"))
            .andExpect(jsonPath("$.content[0].afterState.targetAmount").doesNotExist())
            .andExpect(jsonPath("$.content[0].afterState.toAccountSyncId").doesNotExist())
            .andReturn().getResponse().getContentAsString();
        assertFalse(history.contains(other.getSyncId().toString()));
        assertFalse(history.contains("USD"));
    }

    @Test void delayedCreationIsDisclosedAfterClosureByCreationEventTime() throws Exception {
        close(); UUID id=UUID.randomUUID();
        send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Late creation"),CREATED,CREATED))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.eventTime.createdAt").value(CREATED.toString()));
        JsonNode rows=operations(false); assertEquals(1,rows.path("totalElements").longValue());
        assertEquals("Late creation",rows.path("content").get(0).path("data").path("title").asString());
        assertFalse(shares.list(group.getId(),member).get(0).balanceVisible());
    }
    @Test void creationOutsideAccessStaysPrivateEvenWhenEditableDateFallsInsideIt() throws Exception {
        close(); UUID id=UUID.randomUUID(); var request=create(id,"Outside");
        request=new SyncCreateEntryRequest(id,request.title(),request.type(),request.amount(),LocalDateTime.ofInstant(CREATED,ZoneOffset.UTC),"",account.getSyncId(),category.getSyncId());
        Instant before=START.minusSeconds(1);
        send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(request,before,before)).andExpect(status().isCreated());
        assertEquals(0,operations(false).path("totalElements").longValue());
    }
    @Test void delayedEditFromInsidePeriodUpdatesRetainedSnapshotButLaterEditDoesNot() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Original"),CREATED,CREATED)).andExpect(status().isCreated());
        close();
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Within period","Published note"),CREATED,CREATED.plusSeconds(60))).andExpect(status().isOk());
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,1,"Private later title","Private later note"),CREATED,END.plusSeconds(1))).andExpect(status().isOk());
        String text=operations(false).toString(); assertTrue(text.contains("Within period")); assertTrue(text.contains("Published note")); assertFalse(text.contains("Private later"));
    }
    @Test void delayedDeletionIsDisclosedAsTombstoneWithoutMovingMoneyTwice() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"To delete"),CREATED,CREATED)).andExpect(status().isCreated());
        close(); UUID command=UUID.randomUUID(); var request=timed(new SyncDeleteEntryRequest(id,0L),CREATED,CREATED.plusSeconds(60));
        String url="/api/sync/timed/entries/"+command+"/delete";
        JsonNode first=tree(send(owner,post(url),request).andExpect(status().isOk()));
        assertEquals(first,tree(send(owner,post(url),request).andExpect(status().isOk())));
        assertEquals(0,operations(false).path("totalElements").longValue()); assertTrue(operations(true).path("content").get(0).path("deleted").asBoolean());
        assertEquals(0,new BigDecimal("100").compareTo(accountRepository.findById(account.getAccount_id()).orElseThrow().getAmount()));
    }
    @Test void deletionOutsidePeriodDoesNotEraseRetainedOperation() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Keep history"),CREATED,CREATED)).andExpect(status().isCreated());
        close(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()+"/delete"),timed(new SyncDeleteEntryRequest(id,0L),CREATED,END.plusSeconds(1))).andExpect(status().isOk());
        assertEquals(1,operations(false).path("totalElements").longValue());
    }
    @Test void replayIncludesEventTimeInCommandIdentity() throws Exception {
        UUID id=UUID.randomUUID(),command=UUID.randomUUID(); String url="/api/sync/timed/entries/"+command;
        var body=timed(create(id,"Retry"),CREATED,CREATED);
        JsonNode first=tree(send(owner,post(url),body).andExpect(status().isCreated()));
        assertEquals(first,tree(send(owner,post(url),body).andExpect(status().isCreated())));
        send(owner,post(url),timed(create(id,"Retry"),CREATED.plusSeconds(1),CREATED.plusSeconds(1))).andExpect(status().isConflict());
        send(owner,post("/api/sync/entries/"+command),create(id,"Retry")).andExpect(status().isConflict());
        assertEquals(1,operations(false).path("totalElements").longValue());
    }
    @Test void oldReceiptRemainsReplayableAndCannotGainTimingByRetry() throws Exception {
        close();
        UUID id=UUID.randomUUID(),command=UUID.randomUUID(); var body=create(id,"Old client");
        String url="/api/sync/entries/"+command;
        JsonNode first=tree(send(owner,post(url),body).andExpect(status().isCreated()));
        assertEquals(first,tree(send(owner,post(url),body).andExpect(status().isCreated())));
        send(owner,post("/api/sync/timed/entries/"+command),timed(body,CREATED,CREATED)).andExpect(status().isConflict());
        assertEquals(0,operations(false).path("totalElements").longValue());
    }
    @Test void unknownLegacyCreationCannotBeBackdatedIntoDisclosure() throws Exception {
        close();
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/entries/"+UUID.randomUUID()),create(id,"Unknown origin")).andExpect(status().isCreated());
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Guessed creation",""),CREATED,CREATED.plusSeconds(1))).andExpect(status().isConflict());
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Still private",""),null,CREATED.plusSeconds(1))).andExpect(status().isOk());
        assertEquals(0,operations(false).path("totalElements").longValue());
    }
    @Test void knownCreationIsImmutableButNeedNotBeRepeatedOnEveryEdit() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Original"),CREATED,CREATED)).andExpect(status().isCreated());
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Wrong origin",""),CREATED.minusSeconds(1),CREATED.plusSeconds(1))).andExpect(status().isConflict());
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Accepted update",""),null,CREATED.plusSeconds(1)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.eventTime.createdAt").value(CREATED.toString()));
    }
    @Test void invalidMissingOrCompoundCreationTimesAreRejected() throws Exception {
        UUID id=UUID.randomUUID(); String url="/api/sync/timed/entries/"+UUID.randomUUID();
        send(owner,post(url),new TimedPersonalSyncRequest<>(create(id,"Invalid"),null)).andExpect(status().isBadRequest());
        send(owner,post(url),timed(create(id,"Invalid"),null,CREATED)).andExpect(status().isBadRequest());
        send(owner,post(url),timed(create(id,"Invalid"),CREATED,null)).andExpect(status().isBadRequest());
        send(owner,post(url),timed(create(id,"Invalid"),CREATED,CREATED.plusSeconds(1))).andExpect(status().isBadRequest());
        assertEquals(0,entryRepository.count());
    }
    @Test void timingCannotBypassOwnershipAndCsrf() throws Exception {
        UUID id=UUID.randomUUID(); var body=timed(create(id,"Private"),CREATED,CREATED); String url="/api/sync/timed/entries/"+UUID.randomUUID();
        send(member,post(url),body).andExpect(status().is4xxClientError());
        mockMvc.perform(post(url).with(user(owner.getUsername())).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andExpect(status().isForbidden());
        assertEquals(0,entryRepository.count());
    }
    @Test void ownerCanRetrieveCanonicalCreationTimeButGroupReaderCannot() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Canonical"),CREATED,CREATED)).andExpect(status().isCreated());
        String url="/api/sync/timed/creation-times/ENTRY/"+id;
        mockMvc.perform(get(url).with(user(owner.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.createdAt").value(CREATED.toString()));
        mockMvc.perform(get(url).with(user(member.getUsername()))).andExpect(status().isNotFound());
    }
    @Test void delayedTransferLifecycleUsesEventTimesAndMasksOtherAccount() throws Exception {
        close(); UUID id=UUID.randomUUID(); var create=new SyncCreateTransferRequest(id,account.getSyncId(),other.getSyncId(),BigDecimal.TEN,EDITABLE_DATE,"Transfer",BigDecimal.TEN);
        send(owner,post("/api/sync/timed/transfers/"+UUID.randomUUID()),timed(create,CREATED,CREATED)).andExpect(status().isCreated());
        var update=new SyncUpdateTransferRequest(id,0L,account.getSyncId(),other.getSyncId(),new BigDecimal("15"),EDITABLE_DATE,"Changed",new BigDecimal("15"));
        send(owner,put("/api/sync/timed/transfers/"+UUID.randomUUID()),timed(update,null,CREATED.plusSeconds(1))).andExpect(status().isOk());
        String text=operations(false).toString(); assertTrue(text.contains("Changed")); assertFalse(text.contains(other.getSyncId().toString()));
        send(owner,post("/api/sync/timed/transfers/"+UUID.randomUUID()+"/delete"),timed(new SyncDeleteTransferRequest(id,1L),null,CREATED.plusSeconds(2))).andExpect(status().isOk());
        assertEquals(0,operations(false).path("totalElements").longValue()); assertEquals(1,operations(true).path("totalElements").longValue());
    }
    @Test void timedEditRestoresDeletedSharedExpenseWithOriginalAuthorAndCreationTime() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Original"),CREATED,CREATED)).andExpect(status().isCreated());
        var original=entryRepository.findOwnedBySyncId(id,owner).orElseThrow(); Instant recorded=original.getRecordedAt(); Long author=original.getCreatedBy().getId();
        send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()+"/delete"),timed(new SyncDeleteEntryRequest(id,0L),null,CREATED.plusSeconds(1))).andExpect(status().isOk());
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Restored edit","Edited before deletion arrived"),CREATED,CREATED.plusSeconds(2)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.eventTime.createdAt").value(CREATED.toString()));
        var restored=entryRepository.findOwnedBySyncId(id,owner).orElseThrow();
        assertEquals(recorded,restored.getRecordedAt()); assertEquals(author,restored.getCreatedBy().getId());
        assertEquals(1,operations(false).path("totalElements").longValue());
        assertEquals(0,new BigDecimal("90").compareTo(accountRepository.findById(account.getAccount_id()).orElseThrow().getAmount()));
    }
    @Test void timedEditRestoresDeletedSharedTransferWithoutLosingCreationMetadata() throws Exception {
        UUID id=UUID.randomUUID(); var create=new SyncCreateTransferRequest(id,account.getSyncId(),other.getSyncId(),BigDecimal.TEN,EDITABLE_DATE,"Transfer",BigDecimal.TEN);
        send(owner,post("/api/sync/timed/transfers/"+UUID.randomUUID()),timed(create,CREATED,CREATED)).andExpect(status().isCreated());
        var original=transferRepository.findOwnedBySyncId(id,owner).orElseThrow(); Instant recorded=original.getRecordedAt();
        send(owner,post("/api/sync/timed/transfers/"+UUID.randomUUID()+"/delete"),timed(new SyncDeleteTransferRequest(id,0L),null,CREATED.plusSeconds(1))).andExpect(status().isOk());
        var update=new SyncUpdateTransferRequest(id,0L,account.getSyncId(),other.getSyncId(),new BigDecimal("15"),EDITABLE_DATE,"Restored",new BigDecimal("15"));
        send(owner,put("/api/sync/timed/transfers/"+UUID.randomUUID()),timed(update,null,CREATED.plusSeconds(2))).andExpect(status().isOk());
        var restored=transferRepository.findOwnedBySyncId(id,owner).orElseThrow(); assertEquals(recorded,restored.getRecordedAt()); assertEquals(owner.getId(),restored.getCreatedBy().getId());
        assertEquals(1,operations(false).path("totalElements").longValue());
        assertEquals(0,new BigDecimal("85").compareTo(accountRepository.findById(account.getAccount_id()).orElseThrow().getAmount()));
    }
    @Test void acceptedOrderAndFieldDeltasKeepPrivateGapFieldsOutOfLaterPublicEdit() throws Exception {
        UUID id=UUID.randomUUID(); send(owner,post("/api/sync/timed/entries/"+UUID.randomUUID()),timed(create(id,"Public title"),CREATED,CREATED)).andExpect(status().isCreated());
        close();
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,0,"Secret gap title","Initial note"),null,END.plusSeconds(10))).andExpect(status().isOk());
        long version=shares.list(group.getId(),owner).get(0).version(); shares.open(group.getId(),account.getAccount_id(),UUID.randomUUID(),new PersonalShareDtos.Open(version,false,false),owner);
        jdbc.update("UPDATE personal_share_period SET opened_at=? WHERE share_id=? AND closed_at IS NULL",Timestamp.from(END.plusSeconds(100)),share);
        send(owner,put("/api/sync/timed/entries/"+UUID.randomUUID()),timed(edit(id,1,"Secret gap title","New public note"),null,END.plusSeconds(101))).andExpect(status().isOk());
        String text=operations(false).toString(); assertTrue(text.contains("Public title")); assertTrue(text.contains("New public note")); assertFalse(text.contains("Secret gap title"));
    }

    @Test void ownerCanMoveOwnEntryToPrivateAccountAndOnlyActiveGroupViewChanges() throws Exception {
        UUID id = UUID.randomUUID();
        send(owner, post("/api/sync/timed/entries/" + UUID.randomUUID()),
            timed(create(id, "Shared expense"), CREATED, CREATED)).andExpect(status().isCreated());
        assertEquals(1, operations(false).path("totalElements").longValue());

        var move = new SyncUpdateEntryRequest(id, 0L, "Shared expense", EntryType.EXPENSE, BigDecimal.TEN,
            EDITABLE_DATE, "", other.getSyncId(), category.getSyncId());
        send(owner, put("/api/sync/timed/entries/" + UUID.randomUUID()), timed(move, null, CREATED.plusSeconds(60)))
            .andExpect(status().isOk());

        assertEquals(0, operations(false).path("totalElements").longValue());
        assertFalse(financialHistory(member).andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString().contains(other.getSyncId().toString()));
        var moved = entryRepository.findBySyncId(id).orElseThrow();
        assertEquals(other.getAccount_id(), moved.getAccount().getAccount_id());
        assertEquals(owner.getId(), moved.getCreatedBy().getId());
    }

    @Test void movingAfterAccessClosesKeepsDisclosedCard() throws Exception {
        UUID id = UUID.randomUUID();
        send(owner, post("/api/sync/timed/entries/" + UUID.randomUUID()),
            timed(create(id, "Retained expense"), CREATED, CREATED)).andExpect(status().isCreated());
        close();

        var move = new SyncUpdateEntryRequest(id, 0L, "Private title", EntryType.EXPENSE, BigDecimal.TEN,
            EDITABLE_DATE, "", other.getSyncId(), category.getSyncId());
        send(owner, put("/api/sync/timed/entries/" + UUID.randomUUID()), timed(move, null, END.plusSeconds(60)))
            .andExpect(status().isOk());

        var rows = operations(false);
        assertEquals(1, rows.path("totalElements").longValue());
        assertEquals("Retained expense", rows.path("content").get(0).path("data").path("title").asString());
    }
    @Test void accountOwnerCanMoveAnEntryAuthoredByAnotherMember() throws Exception {
        Entry entry = new Entry("Member expense", EntryType.EXPENSE, BigDecimal.TEN, EDITABLE_DATE,
            "", category, account, owner);
        entry.recordCreation(member);
        entryRepository.saveAndFlush(entry);
        account.setAmount(new BigDecimal("90"));
        other.setCurrencyCode("USD");
        accountRepository.flush();
        var move = new SyncUpdateEntryRequest(entry.getSyncId(), 0L, "Member expense",
            EntryType.EXPENSE, BigDecimal.TEN, EDITABLE_DATE, "", other.getSyncId(), category.getSyncId());
        send(owner, put("/api/sync/timed/entries/" + UUID.randomUUID()), timed(move, null, Instant.now()))
            .andExpect(status().isOk());
        assertEquals(member.getId(), entry.getCreatedBy().getId());
        assertEquals(other.getAccount_id(), entry.getAccount().getAccount_id());
        assertEquals(0, account.getAmount().compareTo(new BigDecimal("100")));
        assertEquals(0, other.getAmount().compareTo(new BigDecimal("-10")));
    }

    @Test void archivingAnAccountPausesItsGrantAndRestoringStartsNewPeriod() throws Exception {
        UUID id = UUID.randomUUID();
        send(owner, post("/api/sync/timed/entries/" + UUID.randomUUID()),
            timed(create(id, "Retained expense"), CREATED, CREATED)).andExpect(status().isCreated());
        account.setArchivedAt(Instant.now());
        accountRepository.flush();

        var paused = shares.list(group.getId(), member).get(0);
        assertTrue(paused.accessGranted());
        assertFalse(paused.active());
        assertFalse(paused.balanceVisible());
        assertEquals(1, operations(false).path("totalElements").longValue());

        account.setArchivedAt(null);
        accountRepository.flush();
        var resumed = shares.list(group.getId(), member).get(0);
        assertTrue(resumed.active());
        assertTrue(resumed.openedAt().isAfter(paused.openedAt()));
        assertEquals(1, operations(false).path("totalElements").longValue());
    }
}
