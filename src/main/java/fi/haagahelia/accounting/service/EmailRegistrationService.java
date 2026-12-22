package fi.haagahelia.accounting.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.model.EmailRegistrationCode;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.EmailRegistrationCodeRepository;
import fi.haagahelia.accounting.repository.UserRepository;

@Service
public class EmailRegistrationService {

    private static final Duration CODE_LIFETIME = Duration.ofMinutes(10);
    private static final Duration RESEND_DELAY = Duration.ofMinutes(1);
    private static final int MAX_ATTEMPTS = 5;
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final EmailRegistrationCodeRepository codes;
    private final UserRepository users;
    private final RegistrationService registrations;
    private final RegistrationEmailSender sender;
    private final EntityManager entities;
    private final byte[] codeSecret;
    private final AuthLimits limits;

    public EmailRegistrationService(AuthLimits limits,
            EmailRegistrationCodeRepository codes, UserRepository users,
            RegistrationService registrations, RegistrationEmailSender sender, EntityManager entities,
            @Value("${REGISTRATION_CODE_SECRET:}") String codeSecret) {
        this.limits = limits;
        this.codes = codes;
        this.users = users;
        this.registrations = registrations;
        this.sender = sender;
        this.entities = entities;
        this.codeSecret = codeSecret.getBytes(StandardCharsets.UTF_8);
    }

    @Transactional
    public UUID requestCode(String address) {
        String email = normalize(address);
        requireCodeSecret();

        Instant now = Instant.now();
        UUID challengeId = UUID.randomUUID();
        var reservation = limits.delivery(email, "registration");
        var existing = codes.findByEmail(email);
        if (existing.isPresent() && now.isBefore(existing.get().getIssuedAt().plus(RESEND_DELAY))) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Wait before requesting another code");
        }
        if (users.existsByVerifiedEmail(email)) {
            return challengeId;
        }

        String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        var request = existing.orElseGet(() -> new EmailRegistrationCode(email));
        request.issue(challengeId, HexFormat.of().formatHex(hash(challengeId, code)), now);
        if (existing.isEmpty()) {
            entities.persist(request);
        }
        // Reserve the address before sending so concurrent requests cannot send multiple codes.
        entities.flush();
        reservation.send(() -> sender.send(email, code, challengeId));
        return challengeId;
    }

    @Transactional
    public Optional<User> confirm(String address, UUID challengeId, String code, String username,
            String password, String passwordConfirm) {
        String email = normalize(address);
        requireCodeSecret();
        var request = checkCode(email, challengeId, code);
        if (request == null) return Optional.empty();
        return Optional.of(createAccount(request, username, password, passwordConfirm));
    }

    @Transactional
    public Optional<UUID> verify(String address, UUID challengeId, String code) {
        String email = normalize(address);
        requireCodeSecret();
        var request = checkCode(email, challengeId, code);
        if (request == null) return Optional.empty();

        UUID token = UUID.randomUUID();
        request.verify(HexFormat.of().formatHex(hash(challengeId, token.toString())), Instant.now());
        return Optional.of(token);
    }

    @Transactional
    public Optional<User> complete(String address, UUID token, String username, String password,
            String passwordConfirm) {
        String email = normalize(address);
        requireCodeSecret();
        var request = codes.findByEmail(email).orElse(null);
        if (request == null || request.getVerifiedAt() == null || token == null
                || !Instant.now().isBefore(request.getVerifiedAt().plus(CODE_LIFETIME))
                || !MessageDigest.isEqual(HexFormat.of().parseHex(request.getCodeHash()),
                        hash(request.getChallengeId(), token.toString()))) {
            return Optional.empty();
        }
        return Optional.of(createAccount(request, username, password, passwordConfirm));
    }

    private EmailRegistrationCode checkCode(String email, UUID challengeId, String code) {
        var request = codes.findByEmail(email).orElse(null);
        if (request == null || request.getVerifiedAt() != null || !request.getChallengeId().equals(challengeId)
                || request.getAttempts() >= MAX_ATTEMPTS
                || !Instant.now().isBefore(request.getIssuedAt().plus(CODE_LIFETIME))) {
            return null;
        }

        if (code == null || !code.matches("[0-9]{6}")
                || !MessageDigest.isEqual(HexFormat.of().parseHex(request.getCodeHash()), hash(challengeId, code))) {
            request.recordFailedAttempt();
            return null;
        }

        return request;
    }

    private User createAccount(EmailRegistrationCode request, String username, String password,
            String passwordConfirm) {
        User user = registrations.registerVerified(username, password, passwordConfirm, request.getEmail());
        codes.delete(request);
        return user;
    }

    public void requireCodeSecret() {
        if (codeSecret.length < 32) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email registration is unavailable");
        }
    }

    public byte[] hash(UUID challengeId, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(codeSecret, "HmacSHA256"));
            return mac.doFinal((challengeId + ":" + code).getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Email code verification is unavailable", exception);
        }
    }

    public String normalize(String address) {
        if (address == null || address.length() > 254) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a valid email address");
        }
        String email = address.strip().toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(email).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a valid email address");
        }
        return email;
    }
}
