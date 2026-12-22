package fi.haagahelia.accounting.service;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.*;
import com.nimbusds.jwt.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AppleIdentityTest {
    @Test void verifiesNonceAudienceAndRevokesWithFreshToken() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("test").generate();
        var client = new ECKeyGenerator(Curve.P_256).generate();
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var apple = new AppleIdentity("team","kid","app",
                Base64.getEncoder().encodeToString(client.toECPrivateKey().getEncoded()),builder);
        String token = token(key,"app");
        server.expect(requestTo("https://appleid.apple.com/auth/keys"))
                .andRespond(withSuccess(new JWKSet(key.toPublicJWK()).toString(),MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://appleid.apple.com/auth/token"))
                .andRespond(withSuccess("{\"id_token\":\""+token+"\",\"refresh_token\":\"fresh\",\"expires_in\":3600}",MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://appleid.apple.com/auth/revoke")).andRespond(withSuccess());
        assertThrows(ResponseStatusException.class, () -> apple.exchange("code",token,"wrong"));
        assertThrows(ResponseStatusException.class, () -> apple.exchange("code",token(key,"other"),"nonce"));
        var result=apple.exchange("code",token,"nonce");
        assertEquals("verified@example.org",result.email());
        apple.revoke(result);
        server.verify();
    }

    private String token(RSAKey key,String audience) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(),
                new JWTClaimsSet.Builder().subject("user").issuer("https://appleid.apple.com").audience(audience)
                        .expirationTime(new Date(System.currentTimeMillis()+60000)).claim("nonce","nonce")
                        .claim("email_verified",true).claim("email","verified@example.org").build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    @Test void verifiesAppleNotificationWithoutIdentityTokenClaims() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("test").generate();
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var apple = new AppleIdentity("team","kid","app","",builder);
        server.expect(requestTo("https://appleid.apple.com/auth/keys"))
                .andRespond(withSuccess(new JWKSet(key.toPublicJWK()).toString(),MediaType.APPLICATION_JSON));
        for (String audience : List.of("another","app")) {
            var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(),
                    new JWTClaimsSet.Builder().issuer("https://appleid.apple.com").audience(audience)
                        .issueTime(new Date()).claim("events",
                            "{\"sub\":\"member\",\"type\":\"consent-revoked\",\"event_time\":1611765847700}").build());
            jwt.sign(new RSASSASigner(key));
            if (audience.equals("app")) {
                assertEquals(new AppleIdentity.Event("consent-revoked","member",1611765847700L),apple.notification(jwt.serialize()));
            } else assertThrows(ResponseStatusException.class, () -> apple.notification(jwt.serialize()));
        }
        assertThrows(ResponseStatusException.class, () -> apple.notification("invalid"));
        server.verify();
    }
}
