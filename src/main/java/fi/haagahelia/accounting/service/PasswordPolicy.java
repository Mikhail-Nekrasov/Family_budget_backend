package fi.haagahelia.accounting.service;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PasswordPolicy {
    private static final Set<String> COMMON = Set.of(
        "password", "password1", "password123", "passw0rd", "p@ssw0rd", "12345678", "123456789",
        "1234567890", "qwertyuiop", "qwerty123", "qwerty12", "iloveyou", "letmein1",
        "admin123", "admin1234", "welcome1", "football", "baseball", "пароль123", "йцукенгш",
        "abcdefgh", "abcd1234", "1q2w3e4r", "familybudget", "family budget", "qazwsxedc");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    @Value("${budget.security.breach-check:true}") private boolean online;

    public void validate(String password) {
        int n = password == null ? 0 : password.codePointCount(0,password.length());
        if (password == null || n < 8 || n > 128 || password.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Password must be between 8 and 128 characters");
        if (COMMON.contains(password.strip().toLowerCase(Locale.ROOT)) || password.matches("(?s)(.)\\1{7,}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"COMMON_PASSWORD");
        if (!online) return;
        try {
            // SHA-1 is only the public Pwned Passwords lookup protocol. Storage uses PBKDF2.
            String hash = HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-1")
                    .digest(password.getBytes(StandardCharsets.UTF_8)));
            var request = HttpRequest.newBuilder(URI.create("https://api.pwnedpasswords.com/range/"+hash.substring(0,5)))
                    .header("Add-Padding","true").header("User-Agent","FamilyBudget-PasswordCheck")
                    .timeout(Duration.ofSeconds(3)).GET().build();
            var response = http.send(request,HttpResponse.BodyHandlers.ofString());
            if (response.statusCode()==200 && response.body().lines().anyMatch(line ->
                    line.startsWith(hash.substring(5)+":") && !line.endsWith(":0")))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"BREACHED_PASSWORD");
        } catch (java.io.IOException unavailable) {
            // Local blocklist was already applied.
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (java.security.NoSuchAlgorithmException missing) { throw new IllegalStateException(missing); }
    }
}
