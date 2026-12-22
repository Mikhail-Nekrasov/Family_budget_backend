package fi.haagahelia.accounting.api;

import fi.haagahelia.accounting.service.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.model.User;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
public class AccountSecurityController {
    private final SecurityProofs proofs;
    private final UserRepository users;
    private final PasswordPolicy policy;
    private final PasswordEncoder passwords;
    private final RegistrationEmailSender mail;
    private final AuthLimits limits;
    private final JdbcTemplate db;
    private final AccountErasure erasure;

    public AccountSecurityController(SecurityProofs proofs, UserRepository users, PasswordPolicy policy,
            PasswordEncoder passwords, RegistrationEmailSender mail, AuthLimits limits, JdbcTemplate db,
            AccountErasure erasure){
        this.proofs=proofs;this.users=users;this.policy=policy;this.passwords=passwords;
        this.mail=mail;this.limits=limits;this.db=db;this.erasure=erasure;
    }
    public record Input(String purpose,String email,String password,UUID id,String code,UUID token,
                        String confirmation,Boolean archive) {}
    @PostMapping("/recovery/code")
    public UUID recovery(@RequestBody Input input){
        return proofs.start(null,"reset",null,input.email());
    }
    public record CodeRequest(String purpose, String email, String password, UUID id, String newPassword) {}
    @PostMapping("/security/code")
    public UUID start(Authentication auth,@RequestBody CodeRequest input){
        if("newEmail".equals(input.purpose()))return proofs.resendNew(auth.getName(),input.id());
        return proofs.start(auth.getName(),input.purpose(),input.password(),input.email(),input.newPassword());
    }
    private UUID check(String name,String purpose,Input input){
        var result=proofs.verify(name,purpose,input.id(),input.code());
        if(result==null)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_CODE");
        return result;
    }
    @PostMapping("/recovery/verify")
    public UUID verifyRecovery(@RequestBody Input input){return check(null,"reset",input);}
    @PostMapping("/security/verify")
    public UUID verify(Authentication auth,@RequestBody Input input){
        return check(auth.getName(),input.purpose(),input);
    }
    public record Language(String userId,String language) {}
    @PostMapping("/security/language")
    @Transactional
    public void language(Authentication auth,@RequestBody Language input) {
        var user=proofs.locked(auth.getName());
        if (!user.getId().toString().equals(input.userId()) ||
                !SecurityMail.language(input.language()).equals(input.language()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_LANGUAGE");
        user.setPreferredLanguage(input.language());
    }

    private void password(User user,Input input,SecurityMail.Event event){
        if(!Objects.equals(input.password(),input.confirmation()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"MISMATCH");
        policy.validate(input.password());
        if(passwords.matches(input.password(),user.getPassword()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"REUSED_PASSWORD");
        user.setPassword(passwords.encode(input.password()));
        user.setAppleOnly(false);
        limits.success(user.getUsername());
        mail.notifyChange(user.getVerifiedEmail(),event);
    }
    @Transactional
    @PostMapping("/recovery/finish")
    public void finishRecovery(@RequestBody Input input){
        var user=proofs.consume(null,"reset",input.id(),input.token()).user();
        password(user,input,SecurityMail.Event.RESET);
        user.setSecurityVersion(user.getSecurityVersion()+1);
        db.update("delete from mobile_refresh_token where user_id=?",user.getId());
    }
    private String current(HttpServletRequest request){
        var hash=(String)request.getSession().getAttribute("mobile");
        if(hash==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Mobile session required");
        return hash;
    }
    @Transactional
    @PostMapping("/security/finish")
    public void finish(Authentication auth,@RequestBody Input input,HttpServletRequest request){
        var result=proofs.consume(auth.getName(),input.purpose(),input.id(),input.token());
        var user=result.user();
        switch(input.purpose()){
            case "password" -> password(user,input,SecurityMail.Event.PASSWORD);
            case "newEmail" -> {
                if(users.existsByVerifiedEmail(result.destination()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"EMAIL_USED");
                var message=SecurityMail.change(SecurityMail.Event.OLD_EMAIL,result.destination());
                mail.notifyChange(user.getVerifiedEmail(),message);
                user.setVerifiedEmail(result.destination());
                mail.notifyChange(user.getVerifiedEmail(),SecurityMail.Event.NEW_EMAIL);
            }
            case "delete" -> {
                if(user.getAppleSubject()!=null) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"APPLE_REQUIRED");
                if(!Boolean.TRUE.equals(input.archive()) && !owned(user).isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"GROUPS");
                erasure.erase(user);
                request.getSession().invalidate();
                return;
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_CODE");
        }
        revokeOthers(user,request);
    }
    @Transactional
    @PostMapping("/security/delete-legacy")
    public void deleteLegacy(Authentication auth, @RequestBody Input input, HttpServletRequest request) {
        User user = proofs.legacyDeletion(auth.getName(), input.password());
        if (!Boolean.TRUE.equals(input.archive()) && !owned(user).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "GROUPS");
        }
        erasure.erase(user);
        request.getSession().invalidate();
    }

    private void revokeOthers(User user,HttpServletRequest request){
        String hash=current(request);
        db.update("delete from mobile_refresh_token where user_id=? and token_hash<>?",user.getId(),hash);
        user.setSecurityVersion(user.getSecurityVersion()+1);
        request.changeSessionId();
        request.getSession().setAttribute("revision",user.getSecurityVersion());
    }
    public record Group(long id,String name){}
    private List<Group> owned(User user){
        return db.query("select id,name from budget_group where owner_id=? and archived_at is null",
                (rs,i)->new Group(rs.getLong(1),rs.getString(2)),user.getId());
    }
    public record Device(UUID id,String name,Instant lastSeen,boolean current){}
    public record Profile(String userId,boolean apple,boolean appleOnly,String username,String email,Instant registeredAt,List<Group> groups,List<Device> devices){}
    @GetMapping("/security")
    public Profile profile(Authentication auth,HttpServletRequest request){
        var u=users.findByUsername(auth.getName());
        var hash=current(request);
        return new Profile(u.getId().toString(),u.getAppleSubject()!=null,u.isAppleOnly(),u.getUsername(),u.getVerifiedEmail(),u.getRegisteredAt(),owned(u),
                db.query("select * from mobile_refresh_token where user_id=? and expires_at>current_timestamp order by last_seen desc",
                    (rs,i)->new Device(rs.getObject("device_id",UUID.class),rs.getString("device_name"),
                      rs.getTimestamp("last_seen").toInstant(),hash.equals(rs.getString("token_hash"))),u.getId()));
    }
    @Transactional
    @PostMapping("/security/revoke")
    public void revoke(Authentication auth,@RequestBody Map<String,String> input,HttpServletRequest request){
        var u=users.findByUsername(auth.getName());
        if("all".equals(input.get("id"))) revokeOthers(u,request);
        else db.update("delete from mobile_refresh_token where user_id=? and device_id=? and token_hash<>?",
                u.getId(),UUID.fromString(input.get("id")),current(request));
    }
}
