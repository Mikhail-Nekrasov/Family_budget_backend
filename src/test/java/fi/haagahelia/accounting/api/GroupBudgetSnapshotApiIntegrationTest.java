package fi.haagahelia.accounting.api;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.TransferWrite;
import fi.haagahelia.accounting.api.dto.GroupDisplayPreference;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.CrossBudgetTransferService;
import fi.haagahelia.accounting.service.GroupService;
import fi.haagahelia.accounting.service.PersonalShareService;

class GroupBudgetSnapshotApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private PersonalShareService shares;
    @Autowired private CrossBudgetTransferService transfers;

    private BudgetGroup group;
    private User member;
    private Account fund;
    private Category category;

    @BeforeEach
    void fixture() {
        group = groupRepository.findById(groups.createGroup("Budget snapshot", owner).id()).orElseThrow();
        member = createUser("snapshot_member");
        membershipRepository.saveAndFlush(new GroupMembership(group, member));
        fund = accountRepository.saveAndFlush(Account.forGroup("Group cash", BigDecimal.TEN, "", group));
        category = categoryRepository.findGroupCategories(group.getId()).stream()
            .filter(value -> value.getType() == EntryType.EXPENSE).findFirst().orElseThrow();
    }

    private ResultActions snapshot(User actor) throws Exception {
        return mockMvc.perform(get("/api/groups/" + group.getId() + "/budget-snapshot").with(user(actor.getUsername())));
    }

    @Test
    void archivingTemporarilyMasksBothPreferences() throws Exception {
        groups.setDisplayPreference(group.getId(),new GroupDisplayPreference(true,true),member);
        group.archive(java.time.Instant.now());
        groupRepository.saveAndFlush(group);
        snapshot(member).andExpect(status().isOk()).andExpect(jsonPath("$.showInPersonalBudget").value(false));
        group.restore();
        groupRepository.saveAndFlush(group);
        mockMvc.perform(get("/api/groups/sync-memberships").with(user(member.getUsername())))
            .andExpect(jsonPath("$[0].showInPersonalBudget").value(true))
            .andExpect(jsonPath("$[0].selectedInSummary").value(true));
    }

    @Test
    void summaryAvailabilityAndSelectionAreIndependentPerMember() throws Exception {
        groups.setDisplayPreference(group.getId(), new GroupDisplayPreference(true), member);
        String route = "/api/groups/sync-memberships";
        mockMvc.perform(get(route).with(user(member.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].showInPersonalBudget").value(true))
            .andExpect(jsonPath("$[0].selectedInSummary").value(false));

        groups.setDisplayPreference(group.getId(), new GroupDisplayPreference(null, true), member);
        groups.setDisplayPreference(group.getId(), new GroupDisplayPreference(false), member);
        mockMvc.perform(get(route).with(user(member.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].showInPersonalBudget").value(false))
            .andExpect(jsonPath("$[0].selectedInSummary").value(true));

        groups.setDisplayPreference(group.getId(), new GroupDisplayPreference(true), member);
        mockMvc.perform(get(route).with(user(member.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].showInPersonalBudget").value(true))
            .andExpect(jsonPath("$[0].selectedInSummary").value(true));
        mockMvc.perform(get(route).with(user(owner.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].showInPersonalBudget").value(false))
            .andExpect(jsonPath("$[0].selectedInSummary").value(false));
    }

    @Test
    void conditionalRefreshChecksMembershipAndIncludesPreferenceChanges() throws Exception {
        String route = "/api/groups/" + group.getId() + "/budget-snapshot";
        String membershipRoute = "/api/groups/sync-memberships";
        String originalTag = snapshot(member).andExpect(status().isOk())
            .andExpect(header().exists("ETag")).andReturn().getResponse().getHeader("ETag");
        mockMvc.perform(get(route).with(user(member.getUsername())).header("If-None-Match", originalTag))
            .andExpect(status().isNotModified())
            .andExpect(header().string("ETag", originalTag)).andExpect(content().string(""));

        groups.setDisplayPreference(group.getId(), new GroupDisplayPreference(true), member);
        mockMvc.perform(get(membershipRoute).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].group.id").value(group.getId()))
            .andExpect(jsonPath("$[0].showInPersonalBudget").value(true));
        mockMvc.perform(get(membershipRoute).with(user(owner.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].showInPersonalBudget").value(false));

        String newTag = mockMvc.perform(get(route).with(user(member.getUsername())).header("If-None-Match", originalTag))
            .andExpect(status().isOk()).andExpect(jsonPath("$.showInPersonalBudget").value(true))
            .andReturn().getResponse().getHeader("ETag");
        org.junit.jupiter.api.Assertions.assertNotEquals(originalTag, newTag);
        groups.leaveGroup(group.getId(), member);
        mockMvc.perform(get(route).with(user(member.getUsername())).header("If-None-Match", newTag))
            .andExpect(status().isForbidden());
        mockMvc.perform(get(membershipRoute).with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void conditionalRefreshReturnsNewSnapshotAfterFinancialChange() throws Exception {
        String route = "/api/groups/" + group.getId() + "/budget-snapshot";
        String originalTag = snapshot(member).andReturn().getResponse().getHeader("ETag");
        Entry entry = Entry.forGroup("New expense", EntryType.EXPENSE, BigDecimal.ONE,
            LocalDateTime.of(2026, 1, 1, 12, 0), "", category, fund, group);
        entryRepository.saveAndFlush(entry);
        mockMvc.perform(get(route).with(user(member.getUsername())).header("If-None-Match", originalTag))
            .andExpect(status().isOk()).andExpect(jsonPath("$.entries[0].title").value("New expense"));
    }

    @Test
    void snapshotIncludesAllPagesAndRemovesDeletedOperationsOnRefresh() throws Exception {
        groups.setDisplayPreference(group.getId(), new GroupDisplayPreference(true), member);
        Entry last = null;
        for (int i = 0; i < 101; ++i) {
            last = Entry.forGroup("Expense " + i, EntryType.EXPENSE, BigDecimal.ONE,
                LocalDateTime.of(2026, 1, 1, 12, 0), "", category, fund, group);
            entryRepository.save(last);
        }
        entryRepository.flush();

        snapshot(member).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.capturedAt").isNotEmpty())
            .andExpect(jsonPath("$.showInPersonalBudget").value(true))
            .andExpect(jsonPath("$.accounts[0].syncId").value(fund.getSyncId().toString()))
            .andExpect(jsonPath("$.entries.length()").value(101));
        entryRepository.delete(last);
        entryRepository.flush();
        snapshot(member).andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(100));

        groups.leaveGroup(group.getId(), member);
        snapshot(member).andExpect(status().isForbidden());
    }

    @Test
    void closedShareRetainsHistoryAndMixedTransferExposesOnlyItsGroupSide() throws Exception {
        Account shared = accountRepository.saveAndFlush(new Account("Shared cash", BigDecimal.TEN, "", owner));
        Long sharedId = shared.getAccount_id();
        shares.open(group.getId(), sharedId, UUID.randomUUID(), new Open(null, false, false), owner);
        var share = shares.list(group.getId(), owner).get(0);
        Category privateCategory = categoryRepository.saveAndFlush(new Category("Food", EntryType.EXPENSE, owner));
        Entry entry = new Entry("Disclosed expense", EntryType.EXPENSE, BigDecimal.ONE, LocalDateTime.now(),
            "", privateCategory, shared, owner);
        entry.recordCreation(owner);
        entryRepository.saveAndFlush(entry);
        shares.close(group.getId(), share.id(), UUID.randomUUID(), owner);

        Account hidden = accountRepository.saveAndFlush(new Account("Hidden counterparty", BigDecimal.TEN, "", owner));
        transfers.create(group.getId(), UUID.randomUUID(), new TransferWrite(UUID.randomUUID(), null, fund.getAccount_id(),
            hidden.getAccount_id(), BigDecimal.ONE, null, LocalDateTime.now(), ""), owner);
        snapshot(member).andExpect(status().isOk())
            .andExpect(jsonPath("$.shares[0].account.balanceVisible").value(false))
            .andExpect(jsonPath("$.shares[0].account.balance").doesNotExist())
            .andExpect(jsonPath("$.shares[0].operations[0].data.title").value("Disclosed expense"))
            .andExpect(jsonPath("$.crossBudgetTransfers[0].legs.length()").value(1))
            .andExpect(jsonPath("$.crossBudgetTransfers[0].legs[0].direction").value("OUTGOING"))
            .andExpect(content().string(not(containsString(hidden.getSyncId().toString()))))
            .andExpect(content().string(not(containsString("Hidden counterparty"))));
    }
}
