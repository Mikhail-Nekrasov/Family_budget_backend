package fi.haagahelia.accounting.api;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import fi.haagahelia.accounting.service.*;

@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@SpringBootTest(properties="REGISTRATION_CODE_SECRET=test-email-code-secret-at-least-32-bytes")
@ActiveProfiles("postgres-test")
@org.springframework.context.annotation.Import(fi.haagahelia.accounting.postgres.PostgresTestConfig.class)
class AppleAuthTest {
    @Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @Autowired RegistrationService registration;
    @Autowired fi.haagahelia.accounting.repository.UserRepository users;
    @MockitoBean AppleIdentity apple;
    @MockitoBean RegistrationEmailSender mail;

    private org.springframework.mock.web.MockHttpSession challenge(String subject, String email) throws Exception {
        var session = new org.springframework.mock.web.MockHttpSession();
        when(apple.exchange(any(),any(),anyString())).thenReturn(new AppleIdentity.Identity(subject,email,"test"));
        call(session,"challenge","{}").andExpect(status().isOk());
        return session;
    }
    private org.springframework.test.web.servlet.ResultActions call(org.springframework.mock.web.MockHttpSession session,
            String path, String data) throws Exception {
        return mvc.perform(post("/api/auth/apple/"+path).session(session).with(csrf())
                .contentType("application/json").content(data));
    }
    @Test void newAccountAndReturningUser() throws Exception {
        var session=challenge("new","apple@example.org");
        call(session,"sign-in","{}").andExpect(jsonPath("$.step").value("register"));
        call(session,"sign-in","{}").andExpect(status().isBadRequest());
        call(session,"complete","{\"username\":\"appleNew\"}").andExpect(jsonPath("$.step").value("signedIn"));
        assertTrue(users.findByAppleSubject("new").isAppleOnly());
        var login=call(challenge("new",null),"sign-in","{}").andExpect(status().isOk()).andReturn();
        var next=(org.springframework.mock.web.MockHttpSession)login.getRequest().getSession(false);
        mvc.perform(post("/api/auth/mobile/token").session(next).with(csrf())).andExpect(status().isOk());
        call(next,"challenge","{}");
        call(next,"manage","{\"action\":\"unlink\"}").andExpect(status().isConflict());
        call(next,"challenge","{}");
        call(next,"manage","{\"action\":\"delete\"}").andExpect(status().isOk());
        verify(apple).revoke(any());
        assertNull(users.findByAppleSubject("new"));
    }
    @Test void matchingEmailRequiresPassword() throws Exception {
        var user=registration.registerVerified("appleLink","strong sample password","strong sample password","applelink@example.org");
        var session=challenge("link","applelink@example.org");
        call(session,"sign-in","{}").andExpect(jsonPath("$.step").value("link"));
        call(session,"complete","{\"password\":\"bad\"}").andExpect(status().isBadRequest());
        assertNull(users.findByAppleSubject("link"));
        call(session,"complete","{\"password\":\"strong sample password\"}").andExpect(status().isOk());
        assertEquals(user.getId(),users.findByAppleSubject("link").getId());
    }
    @Test void cannotManageAnonymousAccount() throws Exception {
        call(challenge("unknown",null),"manage","{\"action\":\"delete\"}").andExpect(status().isUnauthorized());
    }

    @Test void relayNeedsReplacementEvenAfterPasswordCreation() throws Exception {
        String email="sample@privaterelay.appleid.com";
        registration.registerApple("relayApple",email,"relay");
        var result=call(challenge("relay",email),"sign-in","{}").andExpect(status().isOk()).andReturn();
        var session=(org.springframework.mock.web.MockHttpSession)result.getRequest().getSession(false);
        mvc.perform(post("/api/auth/mobile/token").session(session).with(csrf())).andExpect(status().isOk());
        call(session,"challenge","{}");
        call(session,"manage","""
                {"action":"password","password":"strong sample password","confirmation":"strong sample password"}
                """).andExpect(status().isOk());
        assertFalse(users.findByAppleSubject("relay").isAppleOnly());
        call(session,"challenge","{}");
        call(session,"manage","{\"action\":\"unlink\"}").andExpect(status().isConflict());
        when(apple.exchange(any(),any(),anyString())).thenReturn(new AppleIdentity.Identity("different",email,"test"));
        call(session,"challenge","{}");
        call(session,"manage","{\"action\":\"delete\"}").andExpect(status().isBadRequest());
        verify(apple,never()).revoke(any());
    }

    @Test void appleEmailOnlyChallengesNewAddress() throws Exception {
        String old="first@privaterelay.appleid.com";
        String target="second@example.org";
        var user=registration.registerApple("appleMail",old,"mail");
        var login=call(challenge("mail",old),"sign-in","{}").andReturn();
        var session=(org.springframework.mock.web.MockHttpSession)login.getRequest().getSession(false);
        mvc.perform(post("/api/auth/mobile/token").session(session).with(csrf())).andExpect(status().isOk());
        verify(mail).notifyChange(eq(old),argThat((SecurityMail.Message m) -> m.subject().equals("New login to Family Budget")));
        clearInvocations(mail);
        String body="{\"email\":\"second@example.org\"}";
        call(session,"email",body).andExpect(status().isBadRequest());
        call(session,"challenge","{}");
        when(apple.exchange(any(),any(),anyString())).thenReturn(new AppleIdentity.Identity("wrong",old,"test"));
        call(session,"email",body).andExpect(status().isBadRequest());
        verifyNoInteractions(mail);
        when(apple.exchange(any(),any(),anyString())).thenReturn(new AppleIdentity.Identity("mail",null,"test"));
        call(session,"challenge","{}");
        var id=call(session,"email",body).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var code=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mail).sendProof(eq(target),code.capture(),any(),eq("newEmail"));
        verifyNoMoreInteractions(mail);
        assertEquals(old,users.findByAppleSubject("mail").getVerifiedEmail());
        String proof="{\"purpose\":\"newEmail\",\"id\":"+id;
        var token=mvc.perform(post("/api/auth/security/verify").with(csrf()).session(session)
                .contentType("application/json").content(proof+",\"code\":\""+code.getValue()+"\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mvc.perform(post("/api/auth/security/finish").with(csrf()).session(session)
                .contentType("application/json").content(proof+",\"token\":"+token+"}"))
                .andExpect(status().isOk());
        assertEquals(user.getId(),users.findByVerifiedEmail(target).getId());
        assertTrue(users.findByAppleSubject("mail").isAppleOnly());
        verify(mail, never()).sendProof(eq(old),any(),any(),any());
        verify(mail).notifyChange(eq(old),argThat((SecurityMail.Message m) -> m.body().contains("se***@example.org") && !m.body().contains(target)));
        verify(mail).notifyChange(target,SecurityMail.Event.NEW_EMAIL);
    }

    @Test void linkedAccountWithPasswordCannotSkipApple() throws Exception {
        var u=registration.registerVerified("appleBoth","strong sample password","strong sample password","both@example.org");
        u.setAppleSubject("both");
        users.saveAndFlush(u);
        var login=call(challenge("both",null),"sign-in","{}").andReturn();
        var session=(org.springframework.mock.web.MockHttpSession)login.getRequest().getSession(false);
        mvc.perform(post("/api/auth/security/code").session(session).with(csrf()).contentType("application/json")
                .content("""
                    {"purpose":"email","email":"bothnew@example.org","password":"strong sample password"}
                    """)).andExpect(status().isForbidden());
        call(session,"challenge","{}");
        call(session,"email","{\"email\":\"bothnew@example.org\"}").andExpect(status().isOk());
        verify(mail).sendProof(eq("bothnew@example.org"),any(),any(),eq("newEmail"));
    }

    @Autowired MobileRefreshTokenService tokens;

    @Test void externalRevocationKeepsPasswordAndLaterAppleLogins() throws Exception {
        var user=registration.registerVerified("appleConsent","strong sample password","strong sample password","consent@example.org");
        user.setAppleSubject("consent");
        users.saveAndFlush(user);
        String passwordToken=tokens.issue(user.getUsername());
        var login=call(challenge("consent",null),"sign-in","{}")
                .andExpect(jsonPath("$.appleUser").value("consent")).andReturn();
        var session=(org.springframework.mock.web.MockHttpSession)login.getRequest().getSession(false);
        mvc.perform(post("/api/auth/mobile/token").session(session).with(csrf())).andExpect(status().isOk());
        String hash=(String)session.getAttribute("mobile");
        assertTrue(tokens.active(hash,user.getId(),java.time.Instant.now()));
        long revoked=System.currentTimeMillis();
        when(apple.notification("event")).thenReturn(new AppleIdentity.Event("consent-revoked","consent",revoked));
        for (int i=0;i<2;i++) {
            mvc.perform(post("/api/auth/apple/notifications").contentType("application/json")
                    .content("{\"payload\":\"event\"}")).andExpect(status().isOk());
            assertFalse(tokens.active(hash,user.getId(),java.time.Instant.now()));
            assertEquals(user.getUsername(),tokens.resolveUsername(passwordToken));
        }
        mvc.perform(get("/api/auth/me").session(session)).andExpect(status().isUnauthorized());
        assertEquals(user.getId(),users.findByAppleSubject("consent").getId());
        var again=call(challenge("consent",null),"sign-in","{}")
                .andExpect(jsonPath("$.step").value("signedIn")).andReturn();
        var newer=(org.springframework.mock.web.MockHttpSession)again.getRequest().getSession(false);
        mvc.perform(post("/api/auth/mobile/token").session(newer).with(csrf())).andExpect(status().isOk());
        mvc.perform(post("/api/auth/apple/notifications").contentType("application/json")
                .content("{\"payload\":\"event\"}")).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").session(newer)).andExpect(status().isOk());
    }
}
