package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.BudgetPreferencesService;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
@Transactional
class DisplayPreferencesIntegrationTest {
    private static final String PATH = "/api/budget-preferences";
    @Autowired private UserRepository users;
    @Autowired private BudgetPreferencesService service;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;

    private User create(String name) {
        User account = new User();
        account.setUsername(name);
        account.setPassword("unused-in-this-test");
        return users.saveAndFlush(account);
    }

    private void update(User owner, String revision, Map<String, ?> patch, int expected) throws Exception {
        mvc.perform(put(PATH).with(user(owner.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("revision", revision, "settings", patch))))
            .andExpect(status().is(expected));
    }

    @Test
    void displayPatchesArePrivateValidatedAndRevisionChecked() throws Exception {
        User first = create("display_first");
        User second = create("display_second");
        String initial = service.get(first).revision();
        mvc.perform(get(PATH).with(user(first.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.displaySupported").value(true));
        update(first, initial, Map.of("display:plainBackground", true, "display:sectorOrder", "amountDescending"), 200);
        update(first, initial, Map.of("display:plainBackground", false), 409);
        String version = service.get(first).revision();
        update(first, version, Map.of("display:pinHomeChart", true), 400);
        update(first, version, Map.of("display:plainBackground", "false"), 400);
        update(first, version, Map.of("display:sectorOrder", "unknown"), 400);
        update(first, version, Map.of("display:sectorOrder", "listOrder"), 200);
        var saved = service.get(first).settings();
        assertTrue(saved.get("display:plainBackground").asBoolean());
        assertEquals("listOrder", saved.get("display:sectorOrder").asString());
        assertFalse(service.get(second).settings().has("display:plainBackground"));
        update(first, service.get(first).revision(), Map.of("display:plainBackground", false), 200);
        assertFalse(service.get(first).settings().get("display:plainBackground").asBoolean());
    }
}
