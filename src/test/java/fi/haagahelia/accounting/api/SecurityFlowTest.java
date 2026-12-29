package fi.haagahelia.accounting.api;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.service.*;

@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@SpringBootTest(properties="REGISTRATION_CODE_SECRET=test-email-code-secret-at-least-32-bytes")
@ActiveProfiles("test")
class SecurityFlowTest {
    @Autowired AccountSecurityController api;
    @Autowired RegistrationService registration;
    @Autowired MobileRefreshTokenService tokens;
    @Autowired SecurityProofs proofs;
    @Autowired AuthLimits limits;
    @MockitoBean RegistrationEmailSender mail;
    private record Login(org.springframework.mock.web.MockHttpSession session, String token) {}

    private Login loginOn(String name, UUID installation) throws Exception {
        var result = mvc.perform(post("/api/auth/login").with(csrf())
                .param("username", name).param("password", "strong sample password"))
                .andExpect(status().isOk()).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) result.getRequest().getSession(false);
        var response = mvc.perform(post("/api/auth/mobile/token").session(session).with(csrf())
                .header("X-Device-Name", "iPhone 13").header("X-Installation-Id", installation.toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        var token = json.readTree(response.getContentAsString()).path("refreshToken").asString();
        assertFalse(token.isBlank());
        return new Login(session, token);
    }

    private org.springframework.test.web.servlet.ResultActions restoreLogin(Login login) throws Exception {
        return mvc.perform(post("/api/auth/mobile/restore").contentType("application/json")
                .content(json.writeValueAsString(java.util.Map.of("refreshToken", login.token()))));
    }

    @Test void revokeAllOthersBlocksOfflineSessionsAndKeepsCurrentLogin() throws Exception {
        String name = "offlineSessions";
        registration.registerVerified(name, "strong sample password", "strong sample password", "offline-sessions@example.org");
        var phone = loginOn(name, UUID.randomUUID());
        var tablet = loginOn(name, UUID.randomUUID());
        var current = loginOn(name, UUID.randomUUID());
        var before = mvc.perform(get("/api/auth/security").session(current.session()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(3, json.readTree(before.getContentAsString()).path("devices").size());

        mvc.perform(post("/api/auth/security/revoke").session(current.session()).with(csrf())
                .contentType("application/json").content("{\"id\":\"all\"}")).andExpect(status().isOk());

        for (var other : java.util.List.of(phone, tablet)) {
            mvc.perform(post("/api/sync/downloads").session(other.session()).with(csrf())
                    .contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
            restoreLogin(other).andExpect(status().isUnauthorized());
        }
        var after = mvc.perform(get("/api/auth/security").session(current.session()))
                .andExpect(status().isOk()).andReturn().getResponse();
        var devices = json.readTree(after.getContentAsString()).path("devices");
        assertEquals(1, devices.size());
        assertTrue(devices.get(0).path("current").asBoolean());
        restoreLogin(current).andExpect(status().isOk());
    }

    @Test void sameModelDifferentInstallationsAndExplicitLogout() throws Exception {
        String name = "knownPhone";
        String email = "known-phone@example.org";
        registration.registerVerified(name, "strong sample password", "strong sample password", email);
        UUID installation = UUID.randomUUID();
        var first = loginOn(name, installation);
        verify(mail).notifyChange(eq(email), any(SecurityMail.Message.class));
        mvc.perform(post("/api/auth/mobile/revoke").contentType("application/json")
                .content(json.writeValueAsString(java.util.Map.of("refreshToken", first.token()))))
                .andExpect(status().is2xxSuccessful());
        restoreLogin(first).andExpect(status().isUnauthorized());
        var again = loginOn(name, installation);
        verify(mail, times(1)).notifyChange(eq(email), any(SecurityMail.Message.class));
        var another = loginOn(name, UUID.randomUUID());
        verify(mail, times(2)).notifyChange(eq(email), any(SecurityMail.Message.class));
        var profile = mvc.perform(get("/api/auth/security").session(another.session()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(2, json.readTree(profile.getContentAsString()).path("devices").size());
        restoreLogin(again).andExpect(status().isOk());
    }


    @Test void missingVerificationPurposeIsRejected() {
        var rejected = assertThrows(ResponseStatusException.class,
                () -> proofs.verify("test", null, UUID.randomUUID(), "123456"));
        assertEquals(400, rejected.getStatusCode().value());
        assertEquals("INVALID_CODE", rejected.getReason());
    }

    @Test void recoveryAcceptsMobilePayloadWithoutArchive() throws Exception {
        String email = "mobile-recovery@example.org";
        registration.registerVerified("mobileRecovery","strong sample password","strong sample password",email);
        var response = mvc.perform(post("/api/auth/recovery/code").with(csrf())
                .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("email",email))))
                .andExpect(status().isOk()).andReturn().getResponse();
        UUID id = UUID.fromString(json.readTree(response.getContentAsString()).asString());
        var code = ArgumentCaptor.forClass(String.class);
        verify(mail).sendRecovery(eq(email),code.capture(),eq(id),any());
        mvc.perform(post("/api/auth/recovery/verify").with(csrf()).contentType("application/json")
                .content(json.writeValueAsString(java.util.Map.of("id",id,"code",code.getValue()))))
                .andExpect(status().isOk());
    }

    @Test void legacyDeletionRejectsIncorrectPassword() throws Exception {
        registration.register("legacyWrong","strong sample password","strong sample password");
        mvc.perform(post("/api/auth/security/delete-legacy").with(csrf()).session(device("legacyWrong"))
                .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("password","wrong"))))
                .andExpect(status().isBadRequest());
        assertNotNull(users.findByUsername("legacyWrong"));
    }

    @Test void verifiedAccountCannotUsePasswordOnlyDeletion() throws Exception {
        String password = "strong sample password";
        registration.registerVerified("verifiedDelete",password,password,"verified-delete@example.org");
        mvc.perform(post("/api/auth/security/delete-legacy").with(csrf()).session(device("verifiedDelete"))
                .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("password",password))))
                .andExpect(status().isConflict());
        assertNotNull(users.findByUsername("verifiedDelete"));
    }

    @Test void repeatedInstallationReplacesOnlyItsOwnLogin() throws Exception {
        String name = "installationTest", password = "strong sample password";
        registration.registerVerified(name,password,password,"install@example.org");
        var first = device(name);
        var response = mvc.perform(post("/api/auth/mobile/token").session(first).with(csrf())
                .header("X-Installation-Id",UUID.randomUUID())).andExpect(status().isOk()).andReturn().getResponse();
        var marker = response.getCookie("fb_install");
        assertNotNull(marker);
        var second = device(name);
        mvc.perform(post("/api/auth/mobile/token").session(second).with(csrf()).cookie(marker))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/security").session(second))
                .andExpect(status().isOk()).andExpect(jsonPath("$.devices.length()").value(1));
        mvc.perform(get("/api/auth/me").session(first)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").session(second)).andExpect(status().isOk());
    }

    @Test void recoveryIsSingleUseAndRevokesDevices(){
        var email="recover@example.org";
        var user=registration.registerVerified("recoverme","original test value","original test value",email);
        var device=tokens.issue(user.getUsername());
        UUID id=proofs.start(null,"reset",null,email);
        var code=ArgumentCaptor.forClass(String.class);
        verify(mail).sendRecovery(eq(email),code.capture(),eq(id),any());
        UUID proof=proofs.verify(null,"reset",id,code.getValue());
        String password="Changed secret value";
        var input=new AccountSecurityController.Input("reset",null,password,id,null,proof,password,false);
        api.finishRecovery(input);
        assertThrows(ResponseStatusException.class,()->api.finishRecovery(input));
        assertThrows(ResponseStatusException.class,()->tokens.resolveUsername(device));
    }
    @Test void rateLimitsAndUnknownAddresses(){
        assertNotNull(proofs.start(null,"reset",null,"missing@example.org"));
        verifyNoInteractions(mail);
        for(int i=1;i<=4;i++)assertEquals(0,limits.attempt("user:limits",true));
        assertEquals(60,limits.attempt("user:limits",true));
        assertEquals(300,AuthLimits.delay(6));
        assertEquals(900,AuthLimits.delay(7));
        assertEquals(1800,AuthLimits.delay(8));
    }
    @Test void separateMailLimits() {
        for (String purpose : java.util.List.of("email","password","delete","reset","registration")) {
            limits.delivery("separate@example.org",purpose);
            assertEquals(429,assertThrows(ResponseStatusException.class,
                () -> limits.delivery("separate@example.org",purpose)).getStatusCode().value());
        }
    }
    @Test void blockCommonPassword(){
        assertThrows(ResponseStatusException.class,()->registration.registerVerified("testCommon","password","password","test@example.org"));
    }
    @Autowired fi.haagahelia.accounting.repository.UserRepository users;

    private String delivered(String email, UUID id, String purpose){
        var code=ArgumentCaptor.forClass(String.class);
        verify(mail).sendProof(eq(email),code.capture(),eq(id),eq(purpose));
        return code.getValue();
    }
    private org.springframework.mock.web.MockHttpServletRequest request(String token){
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.getSession().setAttribute("mobile",MobileRefreshTokenService.hash(token));
        return request;
    }
    @Test void emailChangeNeedsTwoProofsAndKeepsOnlyCurrentDevice(){
        String old="current@example.org", target="target@example.org", password="old user password";
        var user=registration.registerVerified("changeEmail",password,password,old);
        var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(user.getUsername(),null);
        String current=tokens.issue(auth.getName()),other=tokens.issue(auth.getName());
        var first=proofs.start(auth.getName(),"email",password,target);
        String code = delivered(old,first,"email");
        var rejected = assertThrows(ResponseStatusException.class,
                () -> proofs.verify(null, "email", first, code));
        assertEquals(400, rejected.getStatusCode().value());
        assertEquals("INVALID_CODE", rejected.getReason());
        var second=proofs.verify(auth.getName(),"email",first,code);
        assertNull(users.findByVerifiedEmail(target));
        UUID proof=proofs.verify(auth.getName(),"newEmail",second,delivered(target,second,"newEmail"));
        var input=new AccountSecurityController.Input("newEmail",null,null,second,null,proof,null,false);
        api.finish(auth,input,request(current));
        assertNull(users.findByVerifiedEmail(old));
        assertEquals(user.getId(),users.findByVerifiedEmail(target).getId());
        assertEquals(auth.getName(),tokens.resolveUsername(current));
        assertThrows(ResponseStatusException.class,()->tokens.resolveUsername(other));
    }
    @Test void passwordChangeRequiresProofAndCannotBeReplayed(){
        String email="pwd@example.org",password="existing test password",next="better long password";
        var user=registration.registerVerified("changePassword",password,password,email);
        var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(user.getUsername(),null);
        var current=tokens.issue(auth.getName());
        var other=tokens.issue(auth.getName());
        assertThrows(ResponseStatusException.class,()->proofs.start(auth.getName(),"password","wrong",null));
        assertThrows(ResponseStatusException.class, () -> proofs.start(auth.getName(),"password",password,null,"aaaaaaaa"));
        verify(mail).welcome(email); verifyNoMoreInteractions(mail);
        var id=proofs.start(auth.getName(),"password",password,null,next);
        var proof=proofs.verify(auth.getName(),"password",id,delivered(email,id,"password"));
        var input=new AccountSecurityController.Input("password",null,next,id,null,proof,next,false);
        api.finish(auth,input,request(current));
        assertThrows(ResponseStatusException.class,()->api.finish(auth,input,request(current)));
        assertEquals(auth.getName(),tokens.resolveUsername(current));
        assertThrows(ResponseStatusException.class, () -> tokens.resolveUsername(other));
    }
    @Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @Autowired tools.jackson.databind.json.JsonMapper json;

    @Test void emailAndNameShareLoginLimits() throws Exception {
        registration.registerVerified("mixedLogin","strong sample password","strong sample password","mixed@example.org");
        for(int i=1;i<=4;i++) mvc.perform(post("/api/auth/login").with(csrf())
                .param("username","mixedLogin").param("password","bad")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/email/login").with(csrf()).contentType("application/json")
                .content("{\"email\":\"mixed@example.org\",\"password\":\"bad\"}"))
            .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.retryAfter").value(60));
    }

    private org.springframework.mock.web.MockHttpSession device(String name) throws Exception {
        var result=mvc.perform(post("/api/auth/login").with(csrf())
                .param("username",name).param("password","strong sample password"))
                .andExpect(status().isOk()).andReturn();
        var session=(org.springframework.mock.web.MockHttpSession)result.getRequest().getSession(false);
        mvc.perform(post("/api/auth/mobile/token").session(session).with(csrf())
                .header("X-Device-Name","iPhone")).andExpect(status().isOk());
        return session;
    }

    @Test void endingOneDeviceAlsoRevokesItsHttpSession() throws Exception {
        registration.registerVerified("deviceTest","strong sample password","strong sample password","devices@example.org");
        var first=device("deviceTest");
        var second=device("deviceTest");
        var response=mvc.perform(get("/api/auth/security").session(second))
                .andExpect(status().isOk()).andReturn().getResponse();
        var devices=json.readTree(response.getContentAsString()).path("devices");
        assertEquals(2,devices.size());
        for(var row:devices)if(!row.path("current").asBoolean()){
            mvc.perform(post("/api/auth/security/revoke").session(second).with(csrf())
                .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("id",row.path("id").asString()))))
                .andExpect(status().isOk());
        }
        mvc.perform(get("/api/auth/me").session(first)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").session(second)).andExpect(status().isOk());
    }

    @Test void confirmedRejectionReleasesOnlyTheFailedReservation() {
        var address = "rejected@example.org";
        limits.delivery(address,"reset");
        var delivery = limits.delivery(address,"email");
        assertThrows(ResponseStatusException.class, () -> delivery.send(() -> {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "Email delivery is unavailable");
        }));
        var retry = limits.delivery(address,"email");
        assertThrows(ResponseStatusException.class, () -> retry.send(() -> {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "EMAIL_STATUS_UNKNOWN");
        }));
        for (String purpose : java.util.List.of("email","reset"))
            assertEquals(429,assertThrows(ResponseStatusException.class,
                () -> limits.delivery(address,purpose)).getStatusCode().value());
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate deviceDb;

    @Test void newDeviceUsesPreviousLanguageAndSurvivesLogout() {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        var original=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        var first=UUID.randomUUID();
        var second=UUID.randomUUID();
        String email="device-language@example.org";
        try {
            request.addHeader("X-App-Language","ru");
            request.addHeader("X-Installation-Id",first.toString());
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
            var user=registration.registerVerified("devLanguage","strong sample password","strong sample password",email);
            tokens.issue(user.getUsername(),"Phone",first,null);
            verify(mail).welcome(email); verifyNoMoreInteractions(mail);
            request.removeHeader("X-App-Language");
            request.addHeader("X-App-Language","vi");
            var token=tokens.issue(user.getUsername(),"iPhone 13",second,null);
            var message=ArgumentCaptor.forClass(SecurityMail.Message.class);
            verify(mail).notifyChange(eq(email),message.capture());
            assertEquals("Новый вход в Family Budget",message.getValue().subject());
            assertTrue(message.getValue().body().contains("iPhone 13"));
            tokens.revoke(token);
            tokens.issue(user.getUsername(),"iPhone 13",second,null);
            verifyNoMoreInteractions(mail);
            deviceDb.update("update known_installation set seen_at=? where account_id=?",
                java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(91))),user.getId());
            tokens.issue(user.getUsername(),"iPhone 13",second,null);
            verify(mail,times(2)).notifyChange(eq(email),any(SecurityMail.Message.class));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(original);
        }
    }
}
