package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import fi.haagahelia.accounting.model.*;

class GroupMemberRoleApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    private BudgetGroup group;
    private User admin;
    private User member;
    private User outsider;

    @BeforeEach
    void createGroupMembers() {
        group = groupRepository.save(new BudgetGroup("Role tests", owner));
        admin = createUser("role_admin");
        member = createUser("role_member");
        outsider = createUser("role_outsider");
        membershipRepository.save(new GroupMembership(group, owner));
        GroupMembership administrator = new GroupMembership(group, admin);
        administrator.setRole(GroupMemberRole.ADMIN);
        membershipRepository.save(administrator);
        membershipRepository.saveAndFlush(new GroupMembership(group, member));
    }

    private void setRole(User actor, User target, String role, int expected) throws Exception {
        mockMvc.perform(put("/api/groups/{group}/members/{user}/role", group.getId(), target.getId())
                .with(user(actor.getUsername())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"role\":" + role + "}"))
            .andExpect(status().is(expected));
    }

    @Test
    void ownerCanPromoteAndDemoteAndRepeatedAssignmentIsIdempotent() throws Exception {
        setRole(owner, member, "\"ADMIN\"", 204);
        setRole(owner, member, "\"ADMIN\"", 204);
        assertEquals(GroupMemberRole.ADMIN, membershipRepository.findByGroup_IdAndUser(group.getId(), member).orElseThrow().getRole());
        setRole(owner, member, "\"MEMBER\"", 204);
        assertEquals(GroupMemberRole.MEMBER, membershipRepository.findByGroup_IdAndUser(group.getId(), member).orElseThrow().getRole());
    }

    @Test
    void administratorCannotAssignRolesIncludingTheirOwn() throws Exception {
        setRole(admin, member, "\"ADMIN\"", 403);
        setRole(admin, admin, "\"MEMBER\"", 403);
    }

    @Test
    void ordinaryMemberAndNonmemberCannotAssignRoles() throws Exception {
        setRole(member, member, "\"ADMIN\"", 403);
        setRole(outsider, member, "\"ADMIN\"", 403);
    }

    @Test
    void ownerCannotChangeOwnRoleOrPromoteANonmember() throws Exception {
        setRole(owner, owner, "\"ADMIN\"", 409);
        setRole(owner, outsider, "\"ADMIN\"", 404);
        assertFalse(membershipRepository.existsByGroup_IdAndUser(group.getId(), outsider));
    }

    @Test
    void invalidAndMissingRolesAreRejected() throws Exception {
        setRole(owner, member, "null", 400);
        setRole(owner, member, "\"OWNER\"", 400);
        mockMvc.perform(put("/api/groups/{group}/members/{user}/role", group.getId(), member.getId())
                .with(user(owner.getUsername())).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void roleChangesRequireCsrf() throws Exception {
        mockMvc.perform(put("/api/groups/{group}/members/{user}/role", group.getId(), member.getId())
                .with(user(owner.getUsername())).contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"ADMIN\"}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void membersListIncludesRolesAndSeparateOwnerFlag() throws Exception {
        mockMvc.perform(get("/api/groups/{group}/members", group.getId()).with(user(member.getUsername())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.username == 'group_api_owner')].owner").value(org.hamcrest.Matchers.contains(true)))
            .andExpect(jsonPath("$[?(@.username == 'role_admin')].role").value(org.hamcrest.Matchers.contains("ADMIN")))
            .andExpect(jsonPath("$[?(@.username == 'role_member')].role").value(org.hamcrest.Matchers.contains("MEMBER")));
    }

    @Test
    void administratorCanInviteButDemotedAdministratorCannot() throws Exception {
        mockMvc.perform(post("/api/groups/{group}/invitations", group.getId())
                .with(user(admin.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"role_outsider\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.invitedByUsername").value(admin.getUsername()));
        setRole(owner, admin, "\"MEMBER\"", 204);
        mockMvc.perform(post("/api/groups/{group}/invitations", group.getId())
                .with(user(admin.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"role_outsider\"}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void administratorCanRemoveOrdinaryMember() throws Exception {
        mockMvc.perform(delete("/api/groups/{group}/members/{user}", group.getId(), member.getId())
                .with(user(admin.getUsername())).with(csrf()))
            .andExpect(status().isNoContent());
        assertFalse(membershipRepository.existsByGroup_IdAndUser(group.getId(), member));
    }

    @Test
    void administratorCannotRemoveAdministratorOrOwner() throws Exception {
        setRole(owner, member, "\"ADMIN\"", 204);
        mockMvc.perform(delete("/api/groups/{group}/members/{user}", group.getId(), member.getId())
                .with(user(admin.getUsername())).with(csrf())).andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/groups/{group}/members/{user}", group.getId(), owner.getId())
                .with(user(admin.getUsername())).with(csrf())).andExpect(status().isConflict());
    }

    @Test
    void ownerCanRemoveAdministratorAndRemovedUserLosesManagementAccess() throws Exception {
        mockMvc.perform(delete("/api/groups/{group}/members/{user}", group.getId(), admin.getId())
                .with(user(owner.getUsername())).with(csrf())).andExpect(status().isNoContent());
        mockMvc.perform(post("/api/groups/{group}/invitations", group.getId())
                .with(user(admin.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"role_outsider\"}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void administratorRoleDoesNotApplyToAnotherGroup() throws Exception {
        BudgetGroup otherGroup = groupRepository.save(new BudgetGroup("Other group", owner));
        membershipRepository.save(new GroupMembership(otherGroup, owner));
        membershipRepository.saveAndFlush(new GroupMembership(otherGroup, admin));
        mockMvc.perform(post("/api/groups/{group}/invitations", otherGroup.getId())
                .with(user(admin.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"role_outsider\"}"))
            .andExpect(status().isForbidden());
    }

    @Test
    void acceptingAdministratorInvitationCreatesOrdinaryMembership() throws Exception {
        mockMvc.perform(post("/api/groups/{group}/invitations", group.getId())
                .with(user(admin.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"role_outsider\"}"))
            .andExpect(status().isCreated());
        Long invitationId = invitationRepository
            .findByInvitedUserOrderByCreatedAtDescIdDesc(outsider).get(0).getId();
        mockMvc.perform(post("/api/group-invitations/{id}/accept", invitationId)
                .with(user(outsider.getUsername())).with(csrf()))
            .andExpect(status().isOk());
        assertEquals(GroupMemberRole.MEMBER,
            membershipRepository.findByGroup_IdAndUser(group.getId(), outsider).orElseThrow().getRole());
    }

    @Test
    void administratorCanLeaveButCannotDeleteGroup() throws Exception {
        mockMvc.perform(delete("/api/groups/{group}", group.getId())
                .with(user(admin.getUsername())).with(csrf())).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/groups/{group}/leave", group.getId())
                .with(user(admin.getUsername())).with(csrf())).andExpect(status().isNoContent());
        assertFalse(membershipRepository.existsByGroup_IdAndUser(group.getId(), admin));
    }
}
