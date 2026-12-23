package fi.haagahelia.accounting.service;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
public class RegistrationEmailSender {

    private final RestClient client;
    private final String apiKey;
    private final String from;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RegistrationEmailSender.class);

    @org.springframework.beans.factory.annotation.Autowired
    public RegistrationEmailSender(
            @Value("${RESEND_API_KEY:}") String apiKey,
            @Value("${REGISTRATION_EMAIL_FROM:Family Budget <onboarding@resend.dev>}") String from) {
        this(apiKey, from, buildClient());
    }

    RegistrationEmailSender(String apiKey, String from, RestClient client) {
        this.client = client;
        this.apiKey = apiKey;
        this.from = from;
    }

    private static RestClient buildClient() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        return RestClient.builder().baseUrl("https://api.resend.com").requestFactory(factory).build();
    }

    public void send(String email, String code, UUID challengeId) {
        var message = SecurityMail.code(code);
        deliver(email,message,challengeId);
    }

    public void sendProof(String email, String code, UUID id, String purpose) {
        deliver(email, BrandedMail.code(SecurityMail.current(),purpose,code), id);
    }

    public void welcome(String email) {
        if (email != null && !email.isBlank()) notifyChange(email, BrandedMail.welcome(SecurityMail.current()));
    }

    public void sendRecovery(String email,String code,UUID id,AuthLimits.Delivery reservation) {
        // Capture the request language before leaving the servlet thread.
        var message = BrandedMail.code(SecurityMail.current(),"reset",code);
        afterCommit(() -> reservation.send(() -> deliver(email,message,id)));
    }
    public void notifyChange(String email,SecurityMail.Event event) {
        notifyChange(email,SecurityMail.change(event,null));
    }
    public void notifyChange(String email,SecurityMail.Message message) {
        if (email == null || email.isBlank()) return;
        afterCommit(() -> deliver(email,message,UUID.randomUUID()));
    }
    private void afterCommit(Runnable send) {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization(){
                public void afterCommit(){ java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {send.run();} catch(RuntimeException failure){
                        org.slf4j.LoggerFactory.getLogger(RegistrationEmailSender.class).warn("Security message delivery failed");
                    }
                }); }
            });
    }
    private void deliver(String email,SecurityMail.Message message,UUID challengeId) {
        if (apiKey.isBlank()) {
            log.warn("Mail delivery unavailable: missing configuration");
            throw unavailable(false);
        }
        // Both attempts must use identical content and the same provider idempotency key.
        var body = Map.of("from", from, "to", List.of(email), "subject", message.subject(), "text", message.body(), "html", message.html());
        for (int attempt=1; attempt<=2; attempt++) {
            try {
                client.post().uri("/emails")
                        .headers(headers -> headers.setBearerAuth(apiKey))
                        .header("Idempotency-Key", "registration/" + challengeId)
                        .body(body).retrieve().toBodilessEntity();
                log.info("Resend accepted message attempt={}",attempt);
                return;
            } catch (org.springframework.web.client.RestClientResponseException ex) {
                int status=ex.getStatusCode().value();
                log.warn("Resend response status={} attempt={}",status,attempt);
                if (attempt==1 && (status==502 || status==503 || status==504)) continue;
                throw unavailable(attempt>1 || status>=500 || status==408 || status==409);
            } catch (org.springframework.web.client.ResourceAccessException ex) {
                log.warn("Resend network failure attempt={}",attempt);
                if (attempt==2) throw unavailable(true);
            } catch (RestClientException ex) {
                log.warn("Resend delivery status unknown");
                throw unavailable(true);
            }
        }
    }

    private ResponseStatusException unavailable(boolean uncertain) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                uncertain ? "EMAIL_STATUS_UNKNOWN" : "Email delivery is unavailable");
    }
}
