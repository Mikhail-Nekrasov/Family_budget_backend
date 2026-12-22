package fi.haagahelia.accounting.service;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.*;
import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AppleIdentity {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AppleIdentity.class);
    private static final String ISSUER = "https://appleid.apple.com";
    private final String team, keyId, client, pem;
    private final RestClient http;
    private JWKSet keys;
    private Instant refreshed = Instant.EPOCH;

    @org.springframework.beans.factory.annotation.Autowired
    public AppleIdentity(@Value("${APPLE_TEAM_ID:}") String team,
                         @Value("${APPLE_KEY_ID:}") String keyId,
                         @Value("${APPLE_CLIENT_ID:com.mikhailnekrasov.familybudget}") String client,
                         @Value("${APPLE_PRIVATE_KEY:}") String pem) {
        this(team, keyId, client, pem, clientBuilder());
    }

    AppleIdentity(String team, String keyId, String client, String pem, RestClient.Builder builder) {
        this.team = team;
        this.keyId = keyId;
        this.client = client;
        this.pem = pem;
        http = builder.baseUrl(ISSUER).build();
    }

    private static RestClient.Builder clientBuilder() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(8000);
        return RestClient.builder().requestFactory(factory);
    }

    public record Identity(String subject, String email, String refreshToken) {
        @Override public String toString() { return "Apple identity"; }
    }
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
    public record Tokens(String id_token, String refresh_token) {
        @Override public String toString() { return "Apple token response"; }
    }

    private String secret() throws Exception {
        if (team.isBlank() || keyId.isBlank()) throw unavailable();
        String data = pem.replace("\\n", "").replaceAll("-----[A-Z ]+-----|\\s", "");
        var key = (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(data)));
        var now = Instant.now();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId).build(),
                new JWTClaimsSet.Builder().issuer(team).subject(client).audience(ISSUER)
                    .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300))).build());
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }

    private synchronized RSAKey key(String id) throws Exception {
        Instant now = Instant.now();
        if (keys == null || refreshed.plusSeconds(3600).isBefore(now)
                || (keys.getKeyByKeyId(id) == null && refreshed.plusSeconds(30).isBefore(now))) {
            keys = JWKSet.parse(http.get().uri("/auth/keys").retrieve().body(String.class));
            refreshed = now;
        }
        if (keys.getKeyByKeyId(id) instanceof RSAKey rsa) return rsa;
        throw invalid();
    }

    private JWTClaimsSet signed(String raw) throws Exception {
        var jwt = SignedJWT.parse(raw);
        String kid = jwt.getHeader().getKeyID();
        if (kid == null || !JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())
                || !jwt.verify(new RSASSAVerifier(key(kid)))) throw invalid();
        var claims = jwt.getJWTClaimsSet();
        if (!ISSUER.equals(claims.getIssuer()) || !claims.getAudience().equals(List.of(client))
                ) throw invalid();
        return claims;
    }

    public record Event(String type, String subject, long time) {}

    public Event notification(String raw) {
        if (raw == null || raw.length()>16384) throw invalid();
        try {
            var claims = signed(raw);
            var now = Instant.now();
            if (claims.getIssueTime()==null || claims.getIssueTime().toInstant().isAfter(now.plusSeconds(300))
                    || (claims.getExpirationTime()!=null && !claims.getExpirationTime().after(new Date()))) throw invalid();
            var event = com.nimbusds.jose.util.JSONObjectUtils.parse(claims.getStringClaim("events"));
            if (!(event.get("type") instanceof String type)
                    || !(event.get("sub") instanceof String sub) || sub.isBlank()
                    || !(event.get("event_time") instanceof Number time)
                    || time.longValue()<=0 || time.longValue()>now.plusSeconds(300).toEpochMilli()) throw invalid();
            return new Event(type,sub,time.longValue());
        } catch (RestClientException e) { throw unavailable(); }
        catch (Exception e) { throw invalid(); }
    }

    private JWTClaimsSet verify(String raw) throws Exception {
        var claims = signed(raw);
        if (claims.getExpirationTime() == null || !claims.getExpirationTime().after(new Date())
                || claims.getSubject() == null || claims.getSubject().isBlank()) throw invalid();
        return claims;
    }

    private RestClient.RequestBodySpec form(String path, String field, String value) throws Exception {
        var data = new LinkedMultiValueMap<String,String>();
        data.add("client_id", client);
        data.add("client_secret", secret());
        data.add(field, value);
        if (path.equals("token")) data.add("grant_type", "authorization_code");
        else data.add("token_type_hint", "refresh_token");
        return http.post().uri("/auth/" + path).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(data);
    }

    public Identity exchange(String code, String token, String nonce) {
        if (code == null || token == null || code.length()>4096 || token.length()>16384) throw invalid();
        String stage = "verify-identity";
        try {
            var claims = verify(token);
            if (!nonce.equals(claims.getStringClaim("nonce"))) throw invalid();
            stage = "exchange-code";
            Tokens result = form("token", "code", code).retrieve().body(Tokens.class);
            stage = "verify-response";
            if (result == null || !claims.getSubject().equals(verify(result.id_token()).getSubject())) throw invalid();
            String email = "true".equals(String.valueOf(claims.getClaim("email_verified")))
                    ? claims.getStringClaim("email") : null;
            return new Identity(claims.getSubject(), email, result.refresh_token());
        } catch (ResponseStatusException | java.text.ParseException e) {
            log.warn("Apple validation failed stage={}",stage);
            if (e instanceof ResponseStatusException response) throw response;
            throw invalid();
        } catch (RestClientResponseException e) {
            log.warn("Apple request failed stage={} status={}",stage,e.getStatusCode().value());
            throw unavailable();
        } catch (Exception e) {
            log.warn("Apple unavailable stage={} type={}",stage,e.getClass().getSimpleName());
            throw unavailable();
        }
    }

    public void revoke(Identity identity) {
        if (identity.refreshToken() == null || identity.refreshToken().isBlank()) throw unavailable();
        try {
            form("revoke", "token", identity.refreshToken()).retrieve().toBodilessEntity();
        } catch (Exception e) { throw unavailable(); }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "APPLE_INVALID");
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "APPLE_UNAVAILABLE");
    }
}
