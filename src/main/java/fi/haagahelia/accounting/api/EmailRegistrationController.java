package fi.haagahelia.accounting.api;

import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.AuthResponse;
import fi.haagahelia.accounting.service.EmailRegistrationService;

@RestController
@RequestMapping("/api/auth/email/register")
public class EmailRegistrationController {

    private final EmailRegistrationService registration;

    public EmailRegistrationController(EmailRegistrationService registration) {
        this.registration = registration;
    }

    @PostMapping("/code")
    public ResponseEntity<Challenge> requestCode(@RequestBody CodeRequest request) {
        UUID challenge;
        try {
            challenge = registration.requestCode(request.email());
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Wait before requesting another code");
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(new Challenge(challenge));
    }

    @PostMapping("/confirm")
    public ResponseEntity<AuthResponse> confirm(@RequestBody Confirmation request) {
        try {
            var user = registration.confirm(request.email(), request.challengeId(), request.code(),
                    request.username(), request.password(), request.passwordConfirm())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "The verification code is invalid or expired"));
            return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                    .body(new AuthResponse(user.getUsername()));
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email address or username is already in use");
        }
    }

    @PostMapping("/verify")
    public ResponseEntity<VerifiedEmail> verify(@RequestBody Verification request) {
        UUID token = registration.verify(request.email(), request.challengeId(), request.code())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "The verification code is invalid or expired"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new VerifiedEmail(token));
    }

    @PostMapping("/complete")
    public ResponseEntity<AuthResponse> complete(@RequestBody Completion request) {
        try {
            var user = registration.complete(request.email(), request.verificationToken(), request.username(),
                    request.password(), request.passwordConfirm())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "Email verification has expired"));
            return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                    .body(new AuthResponse(user.getUsername()));
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email address or username is already in use");
        }
    }

    public record Verification(String email, UUID challengeId, String code) {}
    public record VerifiedEmail(UUID verificationToken) {}
    public record Completion(String email, UUID verificationToken, String username,
            String password, String passwordConfirm) {}

    public record CodeRequest(String email) {}
    public record Challenge(UUID challengeId) {}
    public record Confirmation(String email, UUID challengeId, String code, String username,
            String password, String passwordConfirm) {}
}
