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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Open;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.GroupService;
import fi.haagahelia.accounting.service.PersonalShareService;
import tools.jackson.databind.json.JsonMapper;

class GroupLifecycleApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private PersonalShareService shares;
    @Autowired private JsonMapper json;
    private Long groupId;
    private User recipient;
    private User admin;

    @BeforeEach
    void fixture() {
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

    @Test
    void ownerCanAssignAnotherMemberAndLeaveInOneRequest() throws Exception {
        mockMvc.perform(get(root() + "/ownership-candidates").with(user(owner.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].eligible").value(true));
        var selection = java.util.Map.of("userId", recipient.getId());
        send(admin, post(root() + "/assign-owner-and-leave"), selection).andExpect(status().isForbidden());
        send(owner, post(root() + "/assign-owner-and-leave"), selection).andExpect(status().isNoContent());
        assertEquals(recipient.getId(), groups.getGroup(groupId, recipient).ownerId());
        mockMvc.perform(get(root()).with(user(owner.getUsername()))).andExpect(status().isForbidden());
    }

    @Test
    void onlyIntendedMemberCanAcceptAndFormerOwnerCanLeave() throws Exception {
        send(admin, post(root() + "/ownership-offer"), java.util.Map.of("recipientId", recipient.getId()))
            .andExpect(status().isForbidden());
        String offer = propose();
        assertEquals(offer, propose());
        assertEquals(owner.getId(), groups.getGroup(groupId, recipient).ownerId());
        mockMvc.perform(post(root() + "/ownership-offer/" + offer + "/accept").with(user(admin.getUsername())).with(csrf()))
            .andExpect(status().isNotFound());
        mockMvc.perform(post(root() + "/ownership-offer/" + offer + "/accept").with(user(recipient.getUsername())).with(csrf()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ownerId").value(recipient.getId()));
        archive(owner, true).andExpect(status().isForbidden());
        groups.leaveGroup(groupId, owner);
        assertEquals(recipient.getId(), groups.getGroup(groupId, recipient).ownerId());
    }

    @Test
    void departingRecipientCannotAcceptAnOldOfferAfterRejoining() throws Exception {
        String oldOffer = propose();
        groups.leaveGroup(groupId, recipient);
        membershipRepository.flush();
        membershipRepository.saveAndFlush(new GroupMembership(groupRepository.findById(groupId).orElseThrow(), recipient));
        assertNotEquals(oldOffer, propose());
        mockMvc.perform(post(root() + "/ownership-offer/" + oldOffer + "/accept").with(user(recipient.getUsername())).with(csrf()))
            .andExpect(status().isNotFound());
        assertEquals(owner.getId(), groups.getGroup(groupId, recipient).ownerId());
    }

    @Test
    void archivePausesSharesAndRestoresAccessWithoutDisclosingOperationsFromThePause() throws Exception {
        Account account = accountRepository.saveAndFlush(new Account("Personal", BigDecimal.TEN, "", owner));
        Long accountId = account.getAccount_id();
        shares.open(groupId, accountId, UUID.randomUUID(), new Open(null, false, false), owner);
        var share = shares.list(groupId, recipient).get(0);
        Category category = categoryRepository.saveAndFlush(new Category("Food", EntryType.EXPENSE, owner));
        Entry entry = new Entry("Retained", EntryType.EXPENSE, BigDecimal.ONE, LocalDateTime.now(), "", category, account, owner);
        entry.recordCreation(owner);
        entryRepository.saveAndFlush(entry);
        String offer = propose();
        User invitee = createUser("lifecycle_invitee");
        Long invitation = groups.inviteUser(groupId, invitee.getUsername(), owner).id();

        archive(admin, true).andExpect(status().isForbidden());
        archive(owner, true).andExpect(status().isOk()).andExpect(jsonPath("$.archivedAt").isNotEmpty());
        assertFalse(shares.list(groupId, recipient).get(0).active());
        assertNull(shares.list(groupId, recipient).get(0).balance());
        assertEquals(1, shares.operations(groupId, share.id(), recipient, false, 0, 20).totalElements());
        assertTrue(accessRepository.findAccess(groupId, accountId).isPresent());
        mockMvc.perform(get(root() + "/accounts").with(user(recipient.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        Entry duringPause = new Entry("Private during pause", EntryType.EXPENSE, BigDecimal.ONE,
            LocalDateTime.now(), "", category, account, owner);
        duringPause.recordCreation(owner);
        entryRepository.saveAndFlush(duringPause);

        mockMvc.perform(get(root() + "/ownership-offer").with(user(recipient.getUsername())))
            .andExpect(status().isNotFound());
        mockMvc.perform(post(root() + "/ownership-offer/" + offer + "/accept").with(user(recipient.getUsername())).with(csrf()))
            .andExpect(status().isConflict());
        send(owner, post(root() + "/invitations"), java.util.Map.of("username", invitee.getUsername()))
            .andExpect(status().isConflict());
        mockMvc.perform(post("/api/group-invitations/" + invitation + "/accept")
            .with(user(invitee.getUsername())).with(csrf())).andExpect(status().isConflict());
        send(owner, post(root() + "/owned-accounts/commands/" + UUID.randomUUID()), java.util.Map.of())
            .andExpect(status().isConflict());
        send(owner, post(root() + "/cross-budget/transfers/commands/" + UUID.randomUUID()), java.util.Map.of())
            .andExpect(status().isConflict());
        send(owner, post(root() + "/shared-accounts/" + share.id() + "/entries/commands/" + UUID.randomUUID()), java.util.Map.of())
            .andExpect(status().isConflict());
        mockMvc.perform(get(root() + "/financial-history").with(user(recipient.getUsername())))
            .andExpect(status().isOk());

        archive(owner, false).andExpect(status().isOk()).andExpect(jsonPath("$.archivedAt").doesNotExist());
        var restored = shares.list(groupId, recipient).get(0);
        assertTrue(restored.active());
        assertNotNull(restored.balance());
        assertEquals(1, shares.operations(groupId, share.id(), recipient, false, 0, 20).totalElements());

        archive(owner, true).andExpect(status().isOk());
        shares.close(groupId, share.id(), UUID.randomUUID(), owner);
        archive(owner, false).andExpect(status().isOk());
        assertFalse(shares.list(groupId, recipient).get(0).active());
        assertNull(shares.list(groupId, recipient).get(0).balance());
        assertEquals(1, shares.operations(groupId, share.id(), recipient, false, 0, 20).totalElements());
    }
}
