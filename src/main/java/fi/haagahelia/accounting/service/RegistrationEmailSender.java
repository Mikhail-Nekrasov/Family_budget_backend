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

    public RegistrationEmailSender(
            @Value("${RESEND_API_KEY:}") String apiKey,
            @Value("${REGISTRATION_EMAIL_FROM:Family Budget <onboarding@resend.dev>}") String from) {
        this.apiKey = apiKey;
        this.from = from;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = RestClient.builder().baseUrl("https://api.resend.com").requestFactory(factory).build();
    }

    public void send(String email, String code, UUID challengeId) {
        deliver(email,"Your Family Budget verification code","Your verification code is " + code + ". It expires in 10 minutes.",challengeId);
    }

    public void sendRecovery(String email,String code,UUID id) {
        afterCommit(() -> send(email,code,id));
    }
    public void notifyChange(String email,String message) {
        afterCommit(() -> deliver(email,"Family Budget security",message,UUID.randomUUID()));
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
    private void deliver(String email,String subject,String text,UUID challengeId) {
        if (apiKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email delivery is unavailable");
        }
        try {
            client.post().uri("/emails")
                    .headers(headers -> headers.setBearerAuth(apiKey))
                    .header("Idempotency-Key", "registration/" + challengeId)
                    .body(Map.of(
                            "from", from,
                            "to", List.of(email),
                            "subject", subject,
                            "text", text))
                    .retrieve().toBodilessEntity();
        } catch (RestClientException exception) {
            // Provider responses may include recipient details.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email delivery is unavailable");
        }
    }
}
