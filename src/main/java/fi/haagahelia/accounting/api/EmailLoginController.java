package fi.haagahelia.accounting.api;

import java.util.Locale;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.AuthResponse;
import fi.haagahelia.accounting.repository.UserRepository;

@RestController
public class EmailLoginController {

    private final UserRepository users;
    private final DaoAuthenticationProvider authentication;
    private final HttpSessionSecurityContextRepository sessions = new HttpSessionSecurityContextRepository();

    public EmailLoginController(UserRepository users, DaoAuthenticationProvider authentication) {
        this.users = users;
        this.authentication = authentication;
    }

    @PostMapping("/api/auth/email/login")
    public ResponseEntity<AuthResponse> login(@RequestBody Credentials body,
            HttpServletRequest request, HttpServletResponse response) {
        var user = body.email() == null || body.email().length() > 254
                ? null : users.findByVerifiedEmail(body.email().strip().toLowerCase(Locale.ROOT));
        try {
            var username = user == null ? UUID.randomUUID().toString() : user.getUsername();
            var principal = authentication.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(username, body.password()));
            if (user == null) throw invalidCredentials();
            var previous = request.getSession(false);
            if (previous != null) previous.invalidate();
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(principal);
            SecurityContextHolder.setContext(context);
            sessions.saveContext(context, request, response);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new AuthResponse(principal.getName()));
        } catch (AuthenticationException exception) {
            throw invalidCredentials();
        }
    }

    private ResponseStatusException invalidCredentials() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
    }

    public record Credentials(String email, String password) {}
}
