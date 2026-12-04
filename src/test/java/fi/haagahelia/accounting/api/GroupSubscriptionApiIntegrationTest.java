package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.context.TestPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.GroupService;
import fi.haagahelia.accounting.service.GroupOperationPermissionService;
import fi.haagahelia.accounting.service.PersonalShareService;
import tools.jackson.databind.json.JsonMapper;

@TestPropertySource(properties = "budget.groups.subscription-enforced=true")
class GroupSubscriptionApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private GroupOperationPermissionService permissions;
    @Autowired private PersonalShareService shares;
    @Autowired private JsonMapper json;
    private Long groupId;
    private User recipient;
    private User admin;

    @BeforeEach
    void fixture() {
        renew(owner);
        groupId = groups.createGroup("Lifecycle", owner).id();
        BudgetGroup group = groupRepository.findById(groupId).orElseThrow();
        recipient = createUser("lifecycle_recipient");
        admin = createUser("lifecycle_admin");
        membershipRepository.save(new GroupMembership(group, recipient));
        GroupMembership administrator = new GroupMembership(group, admin);
        administrator.setRole(GroupMemberRole.ADMIN);
        membershipRepository.saveAndFlush(administrator);
    }

    private String root() {
        return "/api/groups/" + groupId;
    }

    private ResultActions send(User actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mockMvc.perform(request.with(user(actor.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String propose() throws Exception {
        var result = send(owner, post(root() + "/ownership-offer"), java.util.Map.of("recipientId", recipient.getId()))
            .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).path("id").asString();
    }

    private ResultActions archive(User actor, boolean archived) throws Exception {
        return send(actor, put(root() + "/archive"), java.util.Map.of("archived", archived));
    }

    private void renew(User user) {
        jdbc.update("""
            INSERT INTO group_subscription_entitlement(user_id, valid_until)
            VALUES (?, statement_timestamp() + interval '1 day')
            ON CONFLICT (user_id) DO UPDATE SET valid_until = EXCLUDED.valid_until
            """, user.getId());
    }

    private void expire() {
        jdbc.update("UPDATE group_subscription_entitlement SET valid_until = statement_timestamp() WHERE user_id = ?", owner.getId());
    }

    private java.util.Map<String, String> account() {
        return java.util.Map.of("syncId", UUID.randomUUID().toString(), "name", "Groceries", "currencyCode", "EUR");
    }

    @Test
    void reportsOnlyTheAuthenticatedUsersEffectiveGroupAccess() throws Exception {
        String path = "/api/subscriptions/group-access";
        mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path).with(user(recipient.getUsername())))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.subscriptionRequired").value(true))
            .andExpect(jsonPath("$.canCreateGroups").value(false));

        UUID token = UUID.randomUUID();
        jdbc.update("INSERT INTO app_store_account_token (user_id, token) VALUES (?, ?)", recipient.getId(), token);
        jdbc.update("""
            INSERT INTO app_store_subscription_link (environment, original_transaction_id, user_id, valid_until)
            VALUES ('SANDBOX', '888888', ?, statement_timestamp() + interval '2 days')
            """, recipient.getId());
        mockMvc.perform(get(path).with(user(recipient.getUsername())))
            .andExpect(jsonPath("$.canCreateGroups").value(false));

        jdbc.update("""
            INSERT INTO app_store_subscription_link (environment, original_transaction_id, user_id, valid_until)
            VALUES ('PRODUCTION', '888888', ?, statement_timestamp() + interval '1 day')
            """, recipient.getId());
        mockMvc.perform(get(path).with(user(recipient.getUsername())))
            .andExpect(jsonPath("$.canCreateGroups").value(true))
            .andExpect(jsonPath("$.validUntil").isString());
        mockMvc.perform(get(path).with(user(owner.getUsername())))
            .andExpect(jsonPath("$.canCreateGroups").value(true));
        expire();
        mockMvc.perform(get(path).with(user(owner.getUsername())))
            .andExpect(jsonPath("$.canCreateGroups").value(false));
    }

    @Test
    void appStoreTokenIsStableAndPrivateToTheAuthenticatedAccount() throws Exception {
        String path = "/api/subscriptions/apple/account-token";
        mockMvc.perform(post(path).with(csrf())).andExpect(status().isUnauthorized());
        mockMvc.perform(post(path).with(user(recipient.getUsername()))).andExpect(status().isForbidden());

        String first = readAppStoreToken(path, owner);
        assertEquals(first, readAppStoreToken(path, owner));
        assertNotEquals(first, readAppStoreToken(path, recipient));
        assertEquals(UUID.fromString(first), jdbc.queryForObject(
            "SELECT token FROM app_store_account_token WHERE user_id = ?", UUID.class, owner.getId()));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM group_subscription_entitlement WHERE user_id = ?", Integer.class, recipient.getId()));
    }

    private String readAppStoreToken(String path, User actor) throws Exception {
        var response = mockMvc.perform(post(path).with(user(actor.getUsername())).with(csrf()))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn().getResponse();
        return json.readTree(response.getContentAsString()).path("appAccountToken").asString();
    }

    @Test
    void ownerSubscriptionControlsWritesForAllMembersAndCanRenew() throws Exception {
        var path = root() + "/owned-accounts/commands/";
        send(owner, post(path + UUID.randomUUID()), account()).andExpect(status().isCreated());
        expire();
        assertEquals("READ_ONLY", groups.getGroup(groupId, recipient).mode().name());
        mockMvc.perform(get(root() + "/owned-accounts").with(user(recipient.getUsername()))).andExpect(status().isOk());
        send(owner, post(path + UUID.randomUUID()), account()).andExpect(status().isForbidden());
        renew(owner);
        assertEquals("ACTIVE", groups.getGroup(groupId, recipient).mode().name());
        send(owner, post(path + UUID.randomUUID()), account()).andExpect(status().isCreated());
    }

    @Test
    void expiryPreservesSharesAndAllowsRevocationButBlocksNewShares() {
        Account account = accountRepository.saveAndFlush(new Account("Personal", BigDecimal.TEN, "", owner));
        Long accountId = account.getAccount_id();
        shares.open(groupId, accountId, UUID.randomUUID(), new Open(null, false, false), owner);
        var share = shares.list(groupId, recipient).get(0);
        expire();
        assertTrue(shares.list(groupId, recipient).get(0).active());
        assertEquals(0, BigDecimal.TEN.compareTo(shares.list(groupId, recipient).get(0).balance()));
        shares.close(groupId, share.id(), UUID.randomUUID(), owner);
        var closed = shares.list(groupId, recipient).get(0);
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
            () -> shares.open(groupId, accountId, UUID.randomUUID(), new Open(closed.version(), false, false), owner));
        assertEquals(403, error.getStatusCode().value());
    }

    @Test
    void expiryAllowsReducingAccessAndBlocksExpansion() {
        expire();
        groups.setMemberRole(groupId, admin.getId(), GroupMemberRole.MEMBER, owner);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
            () -> groups.setMemberRole(groupId, recipient.getId(), GroupMemberRole.ADMIN, owner));
        groups.removeMember(groupId, admin.getId(), owner);
        groups.leaveGroup(groupId, recipient);
    }

    @Test
    void permissionReductionCannotBeCombinedWithExpansion() {
        Account account = accountRepository.saveAndFlush(new Account("Shared", BigDecimal.TEN, "", owner));
        Long accountId = account.getAccount_id();
        shares.open(groupId, accountId, UUID.randomUUID(), new Open(null, false, false), owner);
        permissions.setPermissions(groupId, accountId, recipient.getId(), true, false, owner);
        expire();
        renew(recipient);
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
            () -> permissions.setPermissions(groupId, accountId, recipient.getId(), false, true, owner));
        assertEquals(403, error.getStatusCode().value());
        var reduced = permissions.setPermissions(groupId, accountId, recipient.getId(), false, false, owner);
        assertFalse(reduced.ownOperations());
        assertFalse(reduced.otherOperations());
    }

    @Test
    void ownershipTransferUsesNewOwnersSubscriptionAndKeepsLifecycleActionsAvailable() throws Exception {
        expire();
        String offerId = propose();
        mockMvc.perform(post(root() + "/ownership-offer/" + offerId + "/accept")
            .with(user(recipient.getUsername())).with(csrf()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("READ_ONLY"));
        renew(owner);
        assertEquals("READ_ONLY", groups.getGroup(groupId, recipient).mode().name());
        archive(recipient, true).andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("ARCHIVED"));
        archive(recipient, false).andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("READ_ONLY"));
        renew(recipient);
        assertEquals("ACTIVE", groups.getGroup(groupId, recipient).mode().name());
    }
}
