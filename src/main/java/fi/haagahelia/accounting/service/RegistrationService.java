package fi.haagahelia.accounting.service;

import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.model.Role;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.RoleRepository;
import fi.haagahelia.accounting.repository.UserRepository;

@Service
public class RegistrationService {

    private final org.springframework.jdbc.core.JdbcTemplate db;
    private final RegistrationEmailSender mail;
    private final PasswordPolicy policy;
    @org.springframework.beans.factory.annotation.Value("${budget.security.legacy-registration:false}") private boolean legacy;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final RegistrationCategoryService registrationCategories;

    public RegistrationService(org.springframework.jdbc.core.JdbcTemplate db, PasswordPolicy policy,
            UserRepository userRepository,
                               RoleRepository roleRepository,
                               PasswordEncoder passwordEncoder,
                               RegistrationCategoryService registrationCategories, RegistrationEmailSender mail) {
        this.mail=mail;
        this.db=db;
        this.policy = policy;
        this.userRepository = userRepository;
        this.roleRepository = roleRepository;
        this.passwordEncoder = passwordEncoder;
        this.registrationCategories = registrationCategories;
    }

    @Transactional
    public User register(String username,
                         String password,
                         String passwordConfirm) {
        if (!legacy) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Verified email required");
        return registerVerified(username, password, passwordConfirm, null);
    }

    @Transactional
    public User registerVerified(String username, String password, String passwordConfirm, String verifiedEmail) {
        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Username is required"
            );
        }

        if (password == null || password.isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Password is required"
            );
        }

        int length = password.codePointCount(0, password.length());
        if (length < 8 || length > 128) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Password must be between 8 and 128 characters"
            );
        }

        if (!password.equals(passwordConfirm)) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Passwords do not match"
            );
        }

        if (verifiedEmail != null) {
            if (username.contains("@") || !username.equals(username.strip()) || username.length()>255)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_USERNAME");
            policy.validate(password);
        }
        return create(username, password, verifiedEmail);
    }

    @Transactional
    public User registerApple(String username, String email, String subject) {
        if (username == null || username.isBlank() || username.contains("@") ||
                !username.equals(username.strip()) || username.length() > 255)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_USERNAME");
        var user = create(username, java.util.UUID.randomUUID().toString(), email);
        user.setAppleOnly(true);
        user.setAppleSubject(subject);
        return user;
    }

    private User create(String username, String password, String verifiedEmail) {
        if (userRepository.findByUsername(username) != null) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "This username already exists"
            );
        }

        Role role = roleRepository.findByName("ROLE_USER");

        if (role == null) {
            role = new Role();
            role.setName("ROLE_USER");
            role = roleRepository.save(role);
        }

        User user = new User();
        user.setUsername(username);
        user.setVerifiedEmail(verifiedEmail);
        user.setPassword(passwordEncoder.encode(password));
        user.setRoles(Set.of(role));

        user.setPreferredLanguage(SecurityMail.current());
        User saved = userRepository.save(user);
        var installation = SecurityMail.installation();
        if (installation != null) {
            userRepository.flush();
            db.update("insert into known_installation(account_id,installation_hash,seen_at) values(?,?,current_timestamp)",
                    saved.getId(), MobileRefreshTokenService.hash(saved.getId()+":"+installation));
        }
        registrationCategories.createForNewUser(saved);
        if (verifiedEmail != null) mail.welcome(verifiedEmail);
        return saved;
    }
}