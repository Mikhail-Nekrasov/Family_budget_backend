package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.GroupAccountOperationPermissionRepository;
import fi.haagahelia.accounting.service.GroupOperationPermissionService;
import fi.haagahelia.accounting.service.GroupAccountService;
import fi.haagahelia.accounting.service.GroupService;

class GroupOperationPermissionApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private GroupAccountOperationPermissionRepository grants;
    @Autowired private GroupAccountService shares;
    @Autowired private GroupService groups;
    @Autowired private fi.haagahelia.accounting.service.PersonalShareService retainedShares;
    private BudgetGroup group;
    private User admin;
    private User member;
    private User outsider;
    private Account personal;
    private Account communal;

    @BeforeEach
    void prepareAccounts() {
        group = groupRepository.save(new BudgetGroup("Permission group", owner));
        admin = createUser("permission_admin");
        member = createUser("permission_member");
        outsider = createUser("permission_outsider");
        membershipRepository.save(new GroupMembership(group, owner));
        GroupMembership administrator = new GroupMembership(group, admin);
        administrator.setRole(GroupMemberRole.ADMIN);
        membershipRepository.save(administrator);
        membershipRepository.saveAndFlush(new GroupMembership(group, member));
        personal = accountRepository.saveAndFlush(new Account("Personal", BigDecimal.TEN, "", owner));
        communal = accountRepository.saveAndFlush(Account.forGroup("Communal", BigDecimal.TEN, "", group));
        accessRepository.saveAndFlush(new GroupAccountAccess(group, personal, AccountPermission.EDIT));
    }

    private void putPermissions(User actor, Account account, User target, String body, int expected) throws Exception {
        mockMvc.perform(put("/api/groups/{group}/accounts/{account}/operation-permissions/{user}",
                group.getId(), account.getAccount_id(), target.getId())
                .with(user(actor.getUsername())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().is(expected));
    }

    private void grant(Account account, User actor, boolean own, boolean other) {
        permissions.setPermissions(group.getId(), account.getAccount_id(), actor.getId(), own, other, owner);
    }

    private void denied(Runnable action) {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class, action::run).getStatusCode());
    }

    private Entry authoredEntry(Account account, User author) {
        Category category = categoryRepository.save(account.isGroupOwned()
            ? Category.forGroup("Food", EntryType.EXPENSE, group, null)
            : new Category("Food", EntryType.EXPENSE, owner));
        Entry entry = account.isGroupOwned()
            ? Entry.forGroup("Expense", EntryType.EXPENSE, BigDecimal.ONE, LocalDateTime.now(), "", category, account, group)
            : new Entry("Expense", EntryType.EXPENSE, BigDecimal.ONE, LocalDateTime.now(), "", category, account, owner);
        if (author != null) entry.recordCreation(author);
        return entryRepository.saveAndFlush(entry);
    }

    @Test
    void personalAccountIsReadOnlyByDefaultEvenWithLegacyEditSharing() {
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), member));
        Entry entry = authoredEntry(personal, member);
        denied(() -> permissions.requireEntryChange(group.getId(), entry.getId(), member));
        assertFalse(accountAccessService.canEdit(personal, member));
    }

    @Test
    void memberCanReadOnlyTheirOwnEffectivePermissions() throws Exception {
        String path = "/api/groups/{group}/accounts/{account}/operation-permissions/me";
        mockMvc.perform(get(path, group.getId(), personal.getAccount_id()).with(user(member.getUsername())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.userId").value(member.getId()))
            .andExpect(jsonPath("$.ownOperations").value(false))
            .andExpect(jsonPath("$.otherOperations").value(false));
        grant(personal, member, false, true);
        mockMvc.perform(get(path, group.getId(), personal.getAccount_id()).with(user(member.getUsername())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ownOperations").value(false))
            .andExpect(jsonPath("$.otherOperations").value(true));
        mockMvc.perform(get(path, group.getId(), personal.getAccount_id()).with(user(outsider.getUsername())))
            .andExpect(status().isForbidden());
    }

    @Test
    void groupAccountDefaultAllowsOwnOperationsButNotOthers() {
        permissions.requireCreate(group.getId(), communal.getAccount_id(), member);
        Entry own = authoredEntry(communal, member);
        Entry other = authoredEntry(communal, owner);
        permissions.requireEntryChange(group.getId(), own.getId(), member);
        denied(() -> permissions.requireEntryChange(group.getId(), other.getId(), member));
    }

    @Test
    void twoFlagsAreIndependentAndAuthorshipIsNotTheLastEditor() {
        Entry own = authoredEntry(personal, member);
        own.setLastEditedBy(admin);
        Entry other = authoredEntry(personal, admin);
        other.setLastEditedBy(member);
        grant(personal, member, true, false);
        permissions.requireCreate(group.getId(), personal.getAccount_id(), member);
        permissions.requireEntryChange(group.getId(), own.getId(), member);
        denied(() -> permissions.requireEntryChange(group.getId(), other.getId(), member));
        grant(personal, member, false, true);
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), member));
        denied(() -> permissions.requireEntryChange(group.getId(), own.getId(), member));
        permissions.requireEntryChange(group.getId(), other.getId(), member);
    }

    @Test
    void unknownHistoricalAuthorDoesNotBecomeTheCurrentUsersOwnOperation() {
        Entry historical = authoredEntry(personal, null);
        grant(personal, member, true, false);
        denied(() -> permissions.requireEntryChange(group.getId(), historical.getId(), member));
        grant(personal, member, false, true);
        permissions.requireEntryChange(group.getId(), historical.getId(), member);
    }

    @Test
    void personalOwnerRetainsAccessAndCannotBeRestrictedByTheirOwnFlags() throws Exception {
        permissions.requireCreate(group.getId(), personal.getAccount_id(), owner);
        Entry other = authoredEntry(personal, member);
        permissions.requireEntryChange(group.getId(), other.getId(), owner);
        putPermissions(owner, personal, owner, "{\"ownOperations\":false,\"otherOperations\":false}", 409);
    }

    @Test
    void onlyPersonalOwnerCanAssignPersonalAccountPermissions() throws Exception {
        String body = "{\"ownOperations\":true,\"otherOperations\":false}";
        putPermissions(admin, personal, member, body, 403);
        putPermissions(member, personal, member, body, 403);
        putPermissions(owner, personal, member, body, 200);
        permissions.requireCreate(group.getId(), personal.getAccount_id(), member);
    }

    @Test
    void groupOwnerCannotOverrideAnotherMembersPersonalAccount() throws Exception {
        Account membersAccount = accountRepository.saveAndFlush(new Account("Member cash", BigDecimal.TEN, "", member));
        accessRepository.saveAndFlush(new GroupAccountAccess(group, membersAccount, AccountPermission.READ));
        putPermissions(owner, membersAccount, admin, "{\"ownOperations\":true,\"otherOperations\":true}", 403);
        putPermissions(member, membersAccount, admin, "{\"ownOperations\":true,\"otherOperations\":false}", 200);
    }

    @Test
    void ownerAndAdministratorManageGroupAccountButDoNotBypassItsFlags() throws Exception {
        String body = "{\"ownOperations\":false,\"otherOperations\":true}";
        putPermissions(member, communal, member, body, 403);
        putPermissions(admin, communal, member, body, 200);
        denied(() -> permissions.requireCreate(group.getId(), communal.getAccount_id(), member));
        putPermissions(owner, communal, admin, "{\"ownOperations\":false,\"otherOperations\":false}", 200);
        denied(() -> permissions.requireCreate(group.getId(), communal.getAccount_id(), admin));
    }

    @Test
    void grantRequiresExistingMemberAndBothExplicitFlags() throws Exception {
        putPermissions(owner, personal, outsider, "{\"ownOperations\":true,\"otherOperations\":true}", 404);
        putPermissions(owner, personal, member, "{\"ownOperations\":true}", 400);
        putPermissions(owner, personal, member, "{\"ownOperations\":null,\"otherOperations\":false}", 400);
        assertEquals(0, grants.count());
    }

    @Test
    void outsidersCannotReadOrChangePermissionsAndCsrfIsRequired() throws Exception {
        putPermissions(outsider, communal, outsider, "{\"ownOperations\":true,\"otherOperations\":true}", 403);
        mockMvc.perform(get("/api/groups/{group}/accounts/{account}/operation-permissions",
                group.getId(), personal.getAccount_id()).with(user(outsider.getUsername())))
            .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/groups/{group}/accounts/{account}/operation-permissions/{user}",
                group.getId(), personal.getAccount_id(), member.getId()).with(user(owner.getUsername()))
                .contentType(MediaType.APPLICATION_JSON).content("{\"ownOperations\":true,\"otherOperations\":true}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void administratorCannotReadPrivateAccountPermissionSettings() throws Exception {
        mockMvc.perform(get("/api/groups/{group}/accounts/{account}/operation-permissions",
                group.getId(), personal.getAccount_id()).with(user(admin.getUsername())))
            .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/groups/{group}/accounts/{account}/operation-permissions",
                group.getId(), communal.getAccount_id()).with(user(admin.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
    }

    @Test
    void permissionsCannotBeCombinedAcrossGroups() {
        BudgetGroup second = groupRepository.save(new BudgetGroup("Second", owner));
        membershipRepository.save(new GroupMembership(second, owner));
        membershipRepository.saveAndFlush(new GroupMembership(second, member));
        accessRepository.saveAndFlush(new GroupAccountAccess(second, personal, AccountPermission.EDIT));
        grant(personal, member, true, true);
        permissions.requireCreate(group.getId(), personal.getAccount_id(), member);
        denied(() -> permissions.requireCreate(second.getId(), personal.getAccount_id(), member));
        denied(() -> permissions.requireCreate(second.getId(), communal.getAccount_id(), member));
    }

    @Test
    void revokedSharingClearsGrantsAndReopeningStartsReadOnly() {
        grant(personal, member, true, true);
        shares.revokeAccess(group.getId(), personal.getAccount_id(), owner);
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), member));
        long version = retainedShares.list(group.getId(), owner).get(0).version();
        retainedShares.open(group.getId(), personal.getAccount_id(), java.util.UUID.randomUUID(),
            new fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open(version, false, false), owner);
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), member));
        assertEquals(0, grants.count());
    }

    @Test
    void leavingAndRejoiningDoesNotRestorePreviousIndividualGrants() {
        grant(personal, member, true, true);
        groups.leaveGroup(group.getId(), member);
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), member));
        membershipRepository.saveAndFlush(new GroupMembership(group, member));
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), member));
        assertEquals(0, grants.count());
    }

    @Test
    void personalOwnerDepartureClosesSharingAndClearsOtherRecipientsGrants() {
        Account account = accountRepository.saveAndFlush(new Account("Member cash", BigDecimal.TEN, "", member));
        accessRepository.saveAndFlush(new GroupAccountAccess(group, account, AccountPermission.READ));
        permissions.setPermissions(group.getId(), account.getAccount_id(), admin.getId(), true, true, member);
        groups.leaveGroup(group.getId(), member);
        denied(() -> permissions.requireCreate(group.getId(), account.getAccount_id(), admin));
        assertEquals(0, grants.count());
    }

    @Test
    void archivedAccountRejectsWritesEvenForPersonalOwner() {
        personal.setArchivedAt(Instant.now());
        denied(() -> permissions.requireCreate(group.getId(), personal.getAccount_id(), owner));
        Entry entry = authoredEntry(personal, owner);
        denied(() -> permissions.requireEntryChange(group.getId(), entry.getId(), owner));
    }

    @Test
    void transferRequiresOwnOperationPermissionOnBothAccounts() {
        grant(personal, member, false, true);
        denied(() -> permissions.requireTransferCreate(group.getId(), communal.getAccount_id(), personal.getAccount_id(), member));
        grant(personal, member, true, false);
        permissions.requireTransferCreate(group.getId(), communal.getAccount_id(), personal.getAccount_id(), member);
        Account secondPersonal = accountRepository.saveAndFlush(new Account("Second personal", BigDecimal.TEN, "", owner));
        accessRepository.saveAndFlush(new GroupAccountAccess(group, secondPersonal, AccountPermission.READ));
        grant(secondPersonal, member, true, false);
        Transfer transfer = new Transfer(secondPersonal, personal, BigDecimal.ONE, "Test");
        transfer.recordCreation(member);
        transfer = transferRepository.saveAndFlush(transfer);
        permissions.requireTransferChange(group.getId(), transfer.getId(), member);
        grant(personal, member, false, false);
        Long transferId = transfer.getId();
        denied(() -> permissions.requireTransferChange(group.getId(), transferId, member));
    }

    @Test
    void contextFreeEntryApiCannotBypassAnIndividualGrant() throws Exception {
        grant(personal, member, true, true);
        Category category = categoryRepository.saveAndFlush(new Category("Member food", EntryType.EXPENSE, member));
        mockMvc.perform(post("/api/entries").with(user(member.getUsername())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"title":"Bypass", "type":"EXPENSE", "amount":1,
                     "dateTime":"2026-12-03T12:00:00", "accountId":%d, "categoryId":%d}
                    """.formatted(personal.getAccount_id(), category.getCategory_id())))
            .andExpect(status().isForbidden());
        assertEquals(0, entryRepository.count());
        assertEquals(0, BigDecimal.TEN.compareTo(personal.getAmount()));
    }

    @Test
    void delayedTransferChecksCurrentGrantsAndMembershipForBothLegs() {
        grant(personal, member, true, false);
        Runnable delayed = () -> permissions.requireTransferCreate(
            group.getId(), communal.getAccount_id(), personal.getAccount_id(), member);
        delayed.run();
        grant(personal, member, false, false);
        denied(delayed);
        grant(personal, member, true, false);
        delayed.run();
        groups.leaveGroup(group.getId(), member);
        denied(delayed);
        assertEquals(0, personal.getAmount().compareTo(BigDecimal.TEN));
        assertEquals(0, communal.getAmount().compareTo(BigDecimal.TEN));
    }
}
