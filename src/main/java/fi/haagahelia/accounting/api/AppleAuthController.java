package fi.haagahelia.accounting.api;

import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.*;
import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth/apple")
@lombok.RequiredArgsConstructor
public class AppleAuthController {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AppleAuthController.class);
    private final RegistrationEmailSender mail;
    private final AppleIdentity apple;
    private final SecurityProofs proofs;
    private final UserRepository users;
    private final UserDetailsServiceImpl principals;
    private final EmailRegistrationService emails;
    private final RegistrationService registrations;
    private final AccountErasure erasure;
    private final AuthLimits limits;
    private final PasswordPolicy policy;
    private final PasswordEncoder passwords;
    private final JdbcTemplate db;

    private record Challenge(String nonce, long until) {}
    private record Pending(String subject, String email, Long account, long until) {}
    public record Input(String code, String token, String password, String confirmation,
                        String username, Boolean archive, String action, String email) {}

    public record Notification(String payload) {
        @Override public String toString() { return "Apple notification"; }
    }

    @PostMapping("/notifications")
    @Transactional
    public void notification(@RequestBody Notification body) {
        var event = apple.notification(body.payload());
        if (!"consent-revoked".equals(event.type())) return;
        // A delayed or repeated notification must never revoke a later sign-in.
        var ids = db.queryForList("select id from users where apple_subject=? for update",Long.class,event.subject());
        for (Long id : ids) {
            db.update("update users set apple_revoked_at_ms=? where id=? and apple_revoked_at_ms<?",
                    event.time(),id,event.time());
            db.update("delete from mobile_refresh_token where user_id=? and apple_login_ms<=?",id,event.time());
        }
    }

    @PostMapping("/challenge")
    public Map<String,String> challenge(HttpSession session) {
        String nonce = UUID.randomUUID().toString();
        session.removeAttribute("applePending");
        session.setAttribute("appleChallenge", new Challenge(nonce, System.currentTimeMillis()+300000));
        log.info("Apple challenge issued");
        return Map.of("nonce",nonce);
    }

    private AppleIdentity.Identity identify(Input input, HttpSession session) {
        synchronized (session) {
            Object value = session.getAttribute("appleChallenge");
            session.removeAttribute("appleChallenge");
            if (!(value instanceof Challenge challenge) || challenge.until() < System.currentTimeMillis())
                throw invalid();
            return apple.exchange(input.code(), input.token(), challenge.nonce());
        }
    }

    @PostMapping("/sign-in")
    @Transactional
    public Map<String,String> login(@RequestBody Input input, HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession();
        var identity = identify(input, session);
        User linked = users.findByAppleSubject(identity.subject());
        if (linked != null) {
            var user = proofs.locked(linked.getUsername());
            if (!identity.subject().equals(user.getAppleSubject())) throw invalid();
            return authenticate(user, request, response);
        }
        String email = emails.normalize(identity.email());
        User account = users.findByVerifiedEmail(email);
        if (account != null && account.getAppleSubject()!=null) throw conflict();
        session.setAttribute("applePending", new Pending(identity.subject(), email,
                account==null ? null : account.getId(), System.currentTimeMillis()+300000));
        return Map.of("step", account==null ? "register" : "link");
    }

    @PostMapping("/complete")
    @Transactional
    public Map<String,String> complete(@RequestBody Input input, HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession();
        if (!(session.getAttribute("applePending") instanceof Pending pending)
                || pending.until()<System.currentTimeMillis()) throw invalid();
        if (users.findByAppleSubject(pending.subject())!=null) throw conflict();
        User user;
        if (pending.account()==null) {
            if (users.existsByVerifiedEmail(pending.email())) throw conflict();
            user = registrations.registerApple(input.username(),pending.email(),pending.subject());
        } else {
            var existing = users.findByVerifiedEmail(pending.email());
            if (existing==null) throw invalid();
            user = proofs.locked(existing.getUsername());
            if (!user.getId().equals(pending.account()) || !pending.email().equals(user.getVerifiedEmail())
                    || user.getAppleSubject()!=null) throw conflict();
            proofs.checkPassword(user.getUsername(),user,input.password());
            limits.success(user.getUsername());
            user.setAppleSubject(pending.subject());
            mail.notifyChange(user.getVerifiedEmail(),SecurityMail.Event.LINK);
        }
        users.flush();
        return authenticate(user,request,response);
    }

    private Map<String,String> authenticate(User user, HttpServletRequest request, HttpServletResponse response) {
        var principal = principals.loadUserByUsername(user.getUsername());
        request.getSession().invalidate();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                principal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(context);
        new HttpSessionSecurityContextRepository().saveContext(context,request,response);
        request.getSession().setAttribute("revision",user.getSecurityVersion());
        request.getSession().setAttribute("appleLoginMs",System.currentTimeMillis());
        return Map.of("step","signedIn","appleUser",user.getAppleSubject());
    }

    @PostMapping("/email")
    @Transactional
    public UUID changeEmail(Authentication auth, @RequestBody Input input, HttpServletRequest request) {
        String stage = "verify-apple";
        try {
            var identity = identify(input, request.getSession());
            stage = "match-account";
            var user = proofs.locked(auth.getName());
            if (!identity.subject().equals(user.getAppleSubject())) throw invalid();
            stage = "prepare-and-send";
            var id = proofs.startAppleEmail(user, input.email());
            log.info("Apple email change code submitted");
            return id;
        } catch (RuntimeException e) {
            log.warn("Apple email change failed stage={} result={}",stage,
                    e instanceof ResponseStatusException r ? r.getStatusCode().value() : 500);
            throw e;
        }
    }

    @PostMapping("/manage")
    @Transactional
    public void manage(Authentication auth, @RequestBody Input input, HttpServletRequest request) {
        var session = request.getSession();
        var identity = identify(input,session);
        var user = proofs.locked(auth.getName());
        if ("link".equals(input.action())) {
            if (user.getAppleSubject()!=null || users.findByAppleSubject(identity.subject())!=null) throw conflict();
            proofs.checkPassword(auth.getName(),user,input.password());
            limits.success(auth.getName());
            user.setAppleSubject(identity.subject());
            mail.notifyChange(user.getVerifiedEmail(),SecurityMail.Event.LINK);
        } else {
            if (!identity.subject().equals(user.getAppleSubject()) || input.action()==null) throw invalid();
            switch (input.action()) {
                case "password" -> {
                    if (!user.isAppleOnly() || !Objects.equals(input.password(),input.confirmation())) throw invalid();
                    policy.validate(input.password());
                    user.setPassword(passwords.encode(input.password()));
                    user.setAppleOnly(false);
                    mail.notifyChange(user.getVerifiedEmail(),SecurityMail.Event.PASSWORD);
                }
                case "unlink" -> {
                    if (user.isAppleOnly() || user.getVerifiedEmail().endsWith("@privaterelay.appleid.com"))
                        throw conflict();
                    apple.revoke(identity);
                    user.setAppleSubject(null);
                    mail.notifyChange(user.getVerifiedEmail(),SecurityMail.Event.UNLINK);
                }
                case "delete" -> {
                    if (!Boolean.TRUE.equals(input.archive()) && !db.queryForList(
                            "select id from budget_group where owner_id=? and archived_at is null",user.getId()).isEmpty())
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"GROUPS");
                    erasure.erase(user);
                    users.flush();
                    apple.revoke(identity);
                    session.invalidate();
                    return;
                }
                default -> throw invalid();
            }
        }
        db.update("delete from mobile_refresh_token where user_id=? and token_hash<>?",
                user.getId(),session.getAttribute("mobile"));
        user.setSecurityVersion(user.getSecurityVersion()+1);
        request.changeSessionId();
        session.setAttribute("revision",user.getSecurityVersion());
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,"APPLE_INVALID");
    }
    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"APPLE_CONFLICT");
    }
}
