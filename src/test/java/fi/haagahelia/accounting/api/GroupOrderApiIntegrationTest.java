package fi.haagahelia.accounting.api;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import fi.haagahelia.accounting.model.GroupMembership;
import fi.haagahelia.accounting.service.GroupService;

class GroupOrderApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;

    @Test
    void savesOrderOnlyForTheCallerAndRejectsGroupsOutsideTheirTab() throws Exception {
        var other = createUser("group_order_other");
        var first = groups.createGroup("First", owner).id();
        var second = groups.createGroup("Second", owner).id();
        membershipRepository.saveAndFlush(new GroupMembership(groupRepository.findById(first).orElseThrow(), other));
        String body = """
            {"archived":false,"groupIds":[%s,%s]}
            """.formatted(second, first);

        mockMvc.perform(put("/api/groups/order").with(user(owner.getUsername())).with(csrf())
            .contentType("application/json").content(body)).andExpect(status().isOk())
            .andExpect(jsonPath("$.active[0]").value(second.intValue()));
        mockMvc.perform(get("/api/groups/order").with(user(owner.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$.active[1]").value(first.intValue()))
            .andExpect(jsonPath("$.archived").isEmpty());
        mockMvc.perform(get("/api/groups/order").with(user(other.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$.active").isEmpty());
        mockMvc.perform(put("/api/groups/order").with(user(other.getUsername())).with(csrf())
            .contentType("application/json").content(body)).andExpect(status().isConflict());
        mockMvc.perform(put("/api/groups/order").with(user(owner.getUsername())).with(csrf())
            .contentType("application/json").content(body.replace("false", "true"))).andExpect(status().isConflict());
    }
}
