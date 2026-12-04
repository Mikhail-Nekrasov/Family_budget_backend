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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.GroupAuditEventRepository;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GroupFinanceApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private GroupAuditEventRepository journal;
    @Autowired private JsonMapper json;
    private BudgetGroup group;
    private User member;
    private User admin;
    private User outsider;
    private Account cash;
    private Account bank;
    private Account yen;
    private Category expense;
    private Category income;
    private static final LocalDateTime DATE = LocalDateTime.of(2026, 12, 3, 10, 0);

    @BeforeEach
    void prepareGroup() {
        Long groupId = groups.createGroup("Finance", owner).id();
        group = groupRepository.findById(groupId).orElseThrow();
        member = createUser("finance_member"); admin = createUser("finance_admin"); outsider = createUser("finance_outsider");
        membershipRepository.save(new GroupMembership(group, member));
        GroupMembership administrator = new GroupMembership(group, admin); administrator.setRole(GroupMemberRole.ADMIN);
        membershipRepository.saveAndFlush(administrator);
        cash = account("Cash", "100", "EUR"); bank = account("Bank", "50", "EUR"); yen = account("Yen", "5000", "JPY");
        expense = categoryRepository.findGroupCategories(groupId).stream().filter(c -> c.getType() == EntryType.EXPENSE).findFirst().orElseThrow();
        income = categoryRepository.findGroupCategories(groupId).stream().filter(c -> c.getType() == EntryType.INCOME).findFirst().orElseThrow();
    }
    private Account account(String name, String balance, String currency) {
        Account account = Account.forGroup(name, new BigDecimal(balance), "", group); account.setCurrencyCode(currency);
        return accountRepository.saveAndFlush(account);
    }
    private ResultActions send(User actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mockMvc.perform(request.with(user(actor.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
    private String root() { return "/api/groups/" + group.getId(); }
    private EntryWrite expense(UUID syncId, Long version, Long accountId, String amount) {
        return new EntryWrite(syncId, version, "Expense", EntryType.EXPENSE, new BigDecimal(amount), DATE, "Note", accountId, expense.getCategory_id());
    }
    private JsonNode createdEntry(User actor, Account account, String amount) throws Exception {
        return tree(send(actor, post(root() + "/entries/commands/" + UUID.randomUUID()), expense(UUID.randomUUID(), null, account.getAccount_id(), amount)).andExpect(status().isCreated()));
    }
    private JsonNode tree(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    private long id(JsonNode result) { return result.path("operation").path("id").longValue(); }
    private void balance(Account account, String expected) {
        assertEquals(0, new BigDecimal(expected).compareTo(accountRepository.findById(account.getAccount_id()).orElseThrow().getAmount()));
    }
    private TransferWrite transfer(UUID syncId, Long version, Account from, Account to, String amount, String target) {
        return new TransferWrite(syncId, version, from.getAccount_id(), to.getAccount_id(), new BigDecimal(amount), target == null ? null : new BigDecimal(target), DATE, "Transfer");
    }

    @Test
    void membersReadOwnedAccountsAndIndependentDefaultCategories() throws Exception {
        mockMvc.perform(get(root() + "/owned-accounts").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        mockMvc.perform(get(root() + "/owned-categories").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(38));
        for (String route : new String[]{"/owned-accounts", "/owned-categories", "/entries", "/transfers", "/financial-history"}) {
            mockMvc.perform(get(root() + route).with(user(outsider.getUsername()))).andExpect(status().isForbidden());
        }
    }

    @Test
    void onlyManagersCreateAccountsAndCreationIsIdempotent() throws Exception {
        AccountWrite body = new AccountWrite(UUID.randomUUID(), null, "Savings", new BigDecimal("20"), "EUR", "", "bank");
        UUID command = UUID.randomUUID();
        send(member, post(root() + "/owned-accounts/commands/" + command), body).andExpect(status().isForbidden());
        String first = send(admin, post(root() + "/owned-accounts/commands/" + command), body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        send(admin, post(root() + "/owned-accounts/commands/" + command), body).andExpect(status().isCreated()).andExpect(content().json(first));
        assertEquals(4, accountRepository.findGroupAccounts(group.getId()).size());
        assertTrue(accountRepository.findGroupAccounts(group.getId()).stream().allMatch(a -> a.getUser() == null));
    }

    @Test
    void expenseCreationUpdatesBalanceAndPreservesAuthorAndJournal() throws Exception {
        JsonNode result = createdEntry(member, cash, "12.50");
        balance(cash, "87.50");
        Entry entry = entryRepository.findById(id(result)).orElseThrow();
        assertNull(entry.getUser()); assertEquals(group.getId(), entry.getGroup().getId());
        assertEquals(member.getId(), entry.getCreatedBy().getId());
        assertEquals(1, journal.count());
        mockMvc.perform(get(root() + "/financial-history").with(user(admin.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].actorUsername").value(member.getUsername()))
            .andExpect(jsonPath("$.content[0].action").value("ENTRY_CREATE"))
            .andExpect(jsonPath("$.content[0].afterState.amount").value(12.50));
    }

    @Test
    void incomeUsesSameEntityAndCreditsBalance() throws Exception {
        EntryWrite request = new EntryWrite(UUID.randomUUID(), null, "Salary", EntryType.INCOME,
            new BigDecimal("40"), DATE, "", cash.getAccount_id(), income.getCategory_id());
        send(member, post(root() + "/entries/commands/" + UUID.randomUUID()), request).andExpect(status().isCreated());
        balance(cash, "140");
    }

    @Test
    void lostCreateResponseIsReplayedWithoutDuplicatingMoneyOrAudit() throws Exception {
        UUID command = UUID.randomUUID(); EntryWrite request = expense(UUID.randomUUID(), null, cash.getAccount_id(), "10");
        String first = send(member, post(root() + "/entries/commands/" + command), request).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        send(member, post(root() + "/entries/commands/" + command), request).andExpect(status().isCreated()).andExpect(content().json(first));
        balance(cash, "90"); assertEquals(1, entryRepository.count()); assertEquals(1, journal.count());
        send(member, post(root() + "/entries/commands/" + command), expense(request.syncId(), null, cash.getAccount_id(), "11"))
            .andExpect(status().isConflict());
        balance(cash, "90");
    }

    @Test
    void updatesOwnEntryAndCannotModifyOthersWithoutGrant() throws Exception {
        JsonNode result = createdEntry(member, cash, "10"); long id = id(result);
        Entry entry = entryRepository.findById(id).orElseThrow(); var recordedAt = entry.getRecordedAt();
        EntryWrite edit = expense(null, 0L, cash.getAccount_id(), "20");
        send(admin, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), edit).andExpect(status().isForbidden());
        permissions.setPermissions(group.getId(), cash.getAccount_id(), admin.getId(), false, true, owner);
        send(admin, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), edit).andExpect(status().isOk())
            .andExpect(jsonPath("$.operation.createdByUserId").value(member.getId().intValue()))
            .andExpect(jsonPath("$.operation.lastEditedByUserId").value(admin.getId().intValue()));
        assertEquals(recordedAt, entry.getRecordedAt()); balance(cash, "80"); assertEquals(2, journal.count());
    }

    @Test
    void staleEditReturnsCurrentStateWithoutChangingBalanceOrJournal() throws Exception {
        long id = id(createdEntry(member, cash, "10"));
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, cash.getAccount_id(), "20"))
            .andExpect(status().isOk());
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, cash.getAccount_id(), "30"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("GROUP_VERSION_CONFLICT"))
            .andExpect(jsonPath("$.serverVersion.amount").value(20)).andExpect(jsonPath("$.serverVersion.version").value(1));
        balance(cash, "80"); assertEquals(2, journal.count());
    }

    @Test
    void movingEntryRequiresRightsAtBothEndsAndSameCurrency() throws Exception {
        long id = id(createdEntry(member, cash, "10"));
        permissions.setPermissions(group.getId(), bank.getAccount_id(), member.getId(), false, false, owner);
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, bank.getAccount_id(), "10"))
            .andExpect(status().isForbidden());
        permissions.setPermissions(group.getId(), bank.getAccount_id(), member.getId(), true, false, owner);
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, yen.getAccount_id(), "10"))
            .andExpect(status().isBadRequest());
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, bank.getAccount_id(), "10"))
            .andExpect(status().isOk());
        balance(cash, "100"); balance(bank, "40");
    }

    @Test
    void deletionAndRetryReverseBalanceOnlyOnceAndKeepAudit() throws Exception {
        JsonNode created = createdEntry(member, cash, "10"); long id = id(created);
        UUID command = UUID.randomUUID();
        for (int attempt = 0; attempt < 2; attempt++) send(member, post(root() + "/entries/" + id + "/delete/commands/" + command), new DeleteWrite(0L)).andExpect(status().isOk());
        balance(cash, "100"); assertEquals(0, entryRepository.count()); assertEquals(2, journal.count());
        send(member, post(root() + "/entries/commands/" + UUID.randomUUID()), expense(UUID.fromString(created.path("operation").path("syncId").asString()), null, cash.getAccount_id(), "10"))
            .andExpect(status().isConflict());
    }

    @Test
    void memberDeparturePreservesFinancialHistoryAndBlocksReplay() throws Exception {
        UUID command = UUID.randomUUID(); EntryWrite request = expense(UUID.randomUUID(), null, cash.getAccount_id(), "10");
        send(member, post(root() + "/entries/commands/" + command), request).andExpect(status().isCreated());
        groups.leaveGroup(group.getId(), member);
        send(member, post(root() + "/entries/commands/" + command), request).andExpect(status().isForbidden());
        mockMvc.perform(get(root() + "/entries").with(user(owner.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$.content[0].createdByUsername").value(member.getUsername()));
        balance(cash, "90"); assertEquals(1, journal.count());
    }

    @Test
    void crossCurrencyTransferIsIdempotentAndJournalled() throws Exception {
        UUID command = UUID.randomUUID(); TransferWrite request = transfer(UUID.randomUUID(), null, cash, yen, "20.25", "3000");
        for (int attempt = 0; attempt < 2; attempt++) send(member, post(root() + "/transfers/commands/" + command), request).andExpect(status().isCreated());
        balance(cash, "79.75"); balance(yen, "8000"); assertEquals(1, transferRepository.count()); assertEquals(1, journal.count());
        Transfer transfer = transferRepository.findAll().get(0); assertEquals(member.getId(), transfer.getCreatedBy().getId()); assertEquals(group.getId(), transfer.getGroup().getId());
    }

    @Test
    void transferUpdateAndDeletePreserveCreatorAndReverseBothBalances() throws Exception {
        JsonNode created = tree(send(member, post(root() + "/transfers/commands/" + UUID.randomUUID()), transfer(UUID.randomUUID(), null, cash, bank, "10", null)).andExpect(status().isCreated()));
        long id = id(created); var recordedAt = transferRepository.findById(id).orElseThrow().getRecordedAt();
        send(member, put(root() + "/transfers/" + id + "/commands/" + UUID.randomUUID()), transfer(null, 0L, cash, yen, "20", "3000"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.operation.version").value(1));
        balance(cash, "80"); balance(bank, "50"); balance(yen, "8000");
        assertEquals(recordedAt, transferRepository.findById(id).orElseThrow().getRecordedAt());
        UUID deletion = UUID.randomUUID();
        for (int attempt = 0; attempt < 2; attempt++) send(member, post(root() + "/transfers/" + id + "/delete/commands/" + deletion), new DeleteWrite(1L)).andExpect(status().isOk());
        balance(cash, "100"); balance(bank, "50"); balance(yen, "5000"); assertEquals(3, journal.count());
        send(owner, put(root() + "/owned-accounts/" + yen.getAccount_id() + "/commands/" + UUID.randomUUID()),
            new AccountWrite(null, yen.getVersion(), "Yen", null, "USD", "", null)).andExpect(status().isConflict());
    }

    @Test
    void transferRequiresOwnPermissionAtBothEndsAndOthersFlagDoesNotPermitCreation() throws Exception {
        permissions.setPermissions(group.getId(), bank.getAccount_id(), member.getId(), false, true, owner);
        send(member, post(root() + "/transfers/commands/" + UUID.randomUUID()), transfer(UUID.randomUUID(), null, cash, bank, "10", null))
            .andExpect(status().isForbidden());
        balance(cash, "100"); balance(bank, "50"); assertEquals(0, journal.count());
    }

    @Test
    void archivedAccountsRejectFinancialChangesUntilManagerRestores() throws Exception {
        long entryId = id(createdEntry(member, cash, "10"));
        send(owner, post(root() + "/owned-accounts/" + cash.getAccount_id() + "/archive/commands/" + UUID.randomUUID()), new ArchiveWrite(cash.getVersion(), true)).andExpect(status().isOk());
        send(member, post(root() + "/entries/commands/" + UUID.randomUUID()), expense(UUID.randomUUID(), null, cash.getAccount_id(), "1")).andExpect(status().isConflict());
        send(member, post(root() + "/entries/" + entryId + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(0L)).andExpect(status().isForbidden());
        send(admin, post(root() + "/owned-accounts/" + cash.getAccount_id() + "/archive/commands/" + UUID.randomUUID()), new ArchiveWrite(cash.getVersion(), false)).andExpect(status().isOk());
        send(member, post(root() + "/entries/" + entryId + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(0L)).andExpect(status().isOk());
        balance(cash, "100");
    }

    @Test
    void openingBalanceAndCurrencyFreezeAfterActivityButCorrectionIsNotIncome() throws Exception {
        long entryId = id(createdEntry(member, cash, "10"));
        AccountWrite change = new AccountWrite(null, cash.getVersion(), "Cash", new BigDecimal("500"), "EUR", "", null);
        send(owner, put(root() + "/owned-accounts/" + cash.getAccount_id() + "/commands/" + UUID.randomUUID()), change).andExpect(status().isConflict());
        send(owner, post(root() + "/owned-accounts/" + cash.getAccount_id() + "/balance/commands/" + UUID.randomUUID()), new BalanceWrite(cash.getVersion(), new BigDecimal("95"), "Counted cash"))
            .andExpect(status().isOk());
        balance(cash, "95"); assertEquals(0, new BigDecimal("100").compareTo(cash.getOpeningBalance())); assertEquals(1, entryRepository.count()); assertEquals(2, journal.count());
        send(member, post(root() + "/entries/" + entryId + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(0L)).andExpect(status().isOk());
        send(owner, put(root() + "/owned-accounts/" + cash.getAccount_id() + "/commands/" + UUID.randomUUID()), new AccountWrite(null, cash.getVersion(), "Cash", null, "USD", "", null))
            .andExpect(status().isConflict());
    }

    @Test
    void groupCannotBeDeletedAfterFinancialHistoryEvenWhenCurrentOperationsAreGone() throws Exception {
        long id = id(createdEntry(member, cash, "10"));
        send(member, post(root() + "/entries/" + id + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(0L)).andExpect(status().isOk());
        mockMvc.perform(delete(root()).with(user(owner.getUsername())).with(csrf())).andExpect(status().isConflict());
        assertEquals(2, journal.count());
    }

    @Test
    void unusedGroupAndItsEmptyOwnedAccountsCanBeDeleted() throws Exception {
        mockMvc.perform(delete(root()).with(user(owner.getUsername())).with(csrf())).andExpect(status().isNoContent());
        assertFalse(groupRepository.existsById(group.getId())); assertFalse(accountRepository.existsById(cash.getAccount_id()));
    }

    @Test
    void personalEndpointsDoNotExposeOrMutateGroupFinancialRecords() throws Exception {
        long id = id(createdEntry(member, cash, "10"));
        mockMvc.perform(get("/api/entries").with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mockMvc.perform(delete("/api/entries/" + id).with(user(member.getUsername())).with(csrf())).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/transfers").with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        balance(cash, "90");
    }

    @Test
    void privateAndOtherGroupReferencesAreRejectedAtomically() throws Exception {
        Account personal = accountRepository.saveAndFlush(new Account("Personal", BigDecimal.TEN, "", member));
        send(member, post(root() + "/entries/commands/" + UUID.randomUUID()), expense(UUID.randomUUID(), null, personal.getAccount_id(), "1")).andExpect(status().isForbidden());
        BudgetGroup other = groupRepository.saveAndFlush(new BudgetGroup("Other", owner));
        Account foreign = accountRepository.saveAndFlush(Account.forGroup("Foreign", BigDecimal.TEN, "", other));
        send(member, post(root() + "/transfers/commands/" + UUID.randomUUID()), transfer(UUID.randomUUID(), null, cash, foreign, "1", null)).andExpect(status().isForbidden());
        balance(cash, "100"); assertEquals(0, entryRepository.count()); assertEquals(0, journal.count());
    }

    @Test
    void invalidAmountCategoryAndMissingVersionsDoNotChangeBalances() throws Exception {
        send(member, post(root() + "/entries/commands/" + UUID.randomUUID()), expense(UUID.randomUUID(), null, yen.getAccount_id(), "1.50")).andExpect(status().isBadRequest());
        send(member, post(root() + "/entries/commands/" + UUID.randomUUID()), new EntryWrite(UUID.randomUUID(), null, "Bad type", EntryType.INCOME, BigDecimal.ONE, DATE, "", cash.getAccount_id(), expense.getCategory_id())).andExpect(status().isBadRequest());
        long id = id(createdEntry(member, cash, "10"));
        send(member, post(root() + "/entries/" + id + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(null)).andExpect(status().isBadRequest());
        balance(cash, "90"); assertEquals(1, journal.count());
    }

    @Test
    void emptyAccountDeletionAlsoRemovesLoadedIndividualGrants() throws Exception {
        permissions.setPermissions(group.getId(), cash.getAccount_id(), member.getId(), false, true, owner);
        send(owner, post(root() + "/owned-accounts/" + cash.getAccount_id() + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(cash.getVersion()))
            .andExpect(status().isOk());
        assertFalse(accountRepository.existsById(cash.getAccount_id()));
    }

    @Test
    void openingBalanceAndCurrencyCanChangeBeforeTheFirstOperation() throws Exception {
        AccountWrite change = new AccountWrite(null, 0L, "Changed", new BigDecimal("25"), "USD", "Updated", "bank");
        send(admin, put(root() + "/owned-accounts/" + cash.getAccount_id() + "/commands/" + UUID.randomUUID()), change)
            .andExpect(status().isOk()).andExpect(jsonPath("$.currencyCode").value("USD"))
            .andExpect(jsonPath("$.balance").value(25));
        send(admin, put(root() + "/owned-accounts/" + cash.getAccount_id() + "/commands/" + UUID.randomUUID()), change)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.serverVersion.version").value(1));
        balance(cash, "25"); assertEquals(1, journal.count());
    }

    @Test
    void conflictResponseIdentifiesANewerServerVersionThatWasSubsequentlyDeleted() throws Exception {
        long id = id(createdEntry(member, cash, "10"));
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, cash.getAccount_id(), "20"))
            .andExpect(status().isOk());
        send(member, post(root() + "/entries/" + id + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(1L))
            .andExpect(status().isOk());
        send(member, put(root() + "/entries/" + id + "/commands/" + UUID.randomUUID()), expense(null, 0L, cash.getAccount_id(), "30"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("GROUP_VERSION_CONFLICT"))
            .andExpect(jsonPath("$.serverDeleted").value(true)).andExpect(jsonPath("$.serverVersion.amount").value(20));
        balance(cash, "100");
    }

    @Test
    void csrfAndPagingAreValidated() throws Exception {
        mockMvc.perform(post(root() + "/entries/commands/" + UUID.randomUUID()).with(user(member.getUsername())).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(expense(UUID.randomUUID(), null, cash.getAccount_id(), "1"))))
            .andExpect(status().isForbidden());
        mockMvc.perform(get(root() + "/entries?size=101").with(user(member.getUsername()))).andExpect(status().isBadRequest());
        mockMvc.perform(get(root() + "/financial-history?page=-1").with(user(member.getUsername()))).andExpect(status().isBadRequest());
    }
}
