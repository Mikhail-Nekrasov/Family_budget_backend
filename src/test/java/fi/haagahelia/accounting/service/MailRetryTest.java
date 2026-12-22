package fi.haagahelia.accounting.service;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class MailRetryTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://api.resend.com");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final RegistrationEmailSender sender = new RegistrationEmailSender("test","sender@example.org",builder.build());
    private final UUID id = UUID.randomUUID();

    @Test void lostResponseUsesSameKey() {
        server.expect(header("Idempotency-Key","registration/"+id))
            .andRespond(withException(new java.net.SocketTimeoutException()));
        server.expect(header("Idempotency-Key","registration/"+id)).andRespond(withSuccess());
        sender.send("recipient@example.org","123456",id);
        server.verify();
    }

    @Test void permanentRejectionIsNotRetried() {
        server.expect(requestTo("https://api.resend.com/emails")).andRespond(withStatus(HttpStatus.BAD_REQUEST));
        var error=assertThrows(ResponseStatusException.class,()->sender.send("recipient@example.org","123456",id));
        assertEquals("Email delivery is unavailable",error.getReason());
        server.verify();
    }

    @Test void ambiguousFailureStopsAfterOneRetry() {
        for(int i=0;i<2;i++) server.expect(header("Idempotency-Key","registration/"+id))
                .andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));
        var error=assertThrows(ResponseStatusException.class,()->sender.send("recipient@example.org","123456",id));
        assertEquals("EMAIL_STATUS_UNKNOWN",error.getReason());
        server.verify();
    }

    @Test void localizesAllTemplatesAndMasksDestination() {
        var original=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        var subjects=new java.util.HashSet<String>();
        try {
            for (String lang:java.util.List.of("en","ru","fr","fi","es","vi")) {
                var request = new org.springframework.mock.web.MockHttpServletRequest();
                request.addHeader("X-App-Language",lang);
                org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
                var code=SecurityMail.code("012345");
                assertTrue(code.body().contains("012345"));
                subjects.add(code.subject());
                for(var event:SecurityMail.Event.values()) {
                    if(event==SecurityMail.Event.DEVICE) continue;
                    var text=SecurityMail.change(event,"mikhail@example.org").body();
                    assertFalse(text.contains("mikhail"));
                    if(event==SecurityMail.Event.OLD_EMAIL)assertTrue(text.contains("mi***@example.org"));
                }
            }
            assertEquals(6,subjects.size());
            assertEquals("en",SecurityMail.language("xx"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(original);
        }
    }
}
