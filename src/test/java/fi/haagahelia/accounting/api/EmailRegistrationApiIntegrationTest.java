package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.RegistrationEmailSender;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "REGISTRATION_CODE_SECRET=test-email-code-secret-at-least-32-bytes")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EmailRegistrationApiIntegrationTest {

    private static final String BASE = "/api/auth/email/register";
    private static final String PASSWORD = "a long unique password";

    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private UserRepository users;
    @MockitoBean private RegistrationEmailSender sender;

    @Test
    void createsAccountAfterConfirmationAndRejectsReusingTheCode() throws Exception {
        String email = "email-registration@example.test";
        String username = "email_registration_test";
        Challenge challenge = issue(email);

        assertNull(users.findByUsername(username));
        send("/code", Map.of("email", email)).andExpect(status().isTooManyRequests());
        confirm(email, challenge.id(), challenge.code(), username).andExpect(status().isCreated());

        var created = users.findByUsername(username);
        assertEquals(email, created.getVerifiedEmail());
        confirm(email, challenge.id(), challenge.code(), "email_registration_replay")
                .andExpect(status().isBadRequest());
        assertNull(users.findByUsername("email_registration_replay"));
    }

    @Test
    void rejectsTheCorrectCodeAfterFiveFailedAttempts() throws Exception {
        String email = "email-registration-locked@example.test";
        String username = "email_registration_locked";
        Challenge challenge = issue(email);
        String wrong = challenge.code().equals("000000") ? "000001" : "000000";

        for (int i = 0; i < 5; i++) {
            confirm(email, challenge.id(), wrong, username).andExpect(status().isBadRequest());
        }

        confirm(email, challenge.id(), challenge.code(), username).andExpect(status().isBadRequest());
        assertNull(users.findByUsername(username));
    }

    private Challenge issue(String email) throws Exception {
        var response = send("/code", Map.of("email", email)).andExpect(status().isAccepted())
                .andReturn().getResponse();
        UUID id = UUID.fromString(json.readTree(response.getContentAsString()).get("challengeId").asText());
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(email), code.capture(), eq(id));
        return new Challenge(id, code.getValue());
    }

    private ResultActions confirm(String email, UUID id, String code, String username) throws Exception {
        return send("/confirm", Map.of("email", email, "challengeId", id, "code", code,
                "username", username, "password", PASSWORD, "passwordConfirm", PASSWORD));
    }

    private ResultActions send(String path, Map<String, ?> body) throws Exception {
        return mvc.perform(post(BASE + path).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private record Challenge(UUID id, String code) {}
}
