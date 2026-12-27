package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.security.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SecurityProofs {
    private final JdbcTemplate db;
    private final AuthLimits limits;
    private final RegistrationEmailSender mail;
    private final EmailRegistrationService codes;
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final EntityManager em;
    private final SecureRandom rng=new SecureRandom();

    private final PasswordPolicy policy;
    public SecurityProofs(PasswordPolicy policy, JdbcTemplate db,AuthLimits limits,RegistrationEmailSender mail,
            EmailRegistrationService codes,UserRepository users,PasswordEncoder passwords,EntityManager em){
        this.policy = policy;
        this.db=db;this.limits=limits;this.mail=mail;this.codes=codes;
        this.users=users;this.passwords=passwords;this.em=em;
    }
    private static ResponseStatusException invalid(){
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_CODE");
    }
    public void checkPassword(String name, User user, String password) {
        if(limits.attempt("user:"+name,false)>0)
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"LOGIN_LIMIT");
        if(password==null || !passwords.matches(password,user.getPassword())){
            limits.attempt("user:"+name,true);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"WRONG_PASSWORD");
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public User legacyDeletion(String name, String password) {
        User user = users.findByUsername(name);
        if (user == null) throw invalid();
        em.refresh(user, LockModeType.PESSIMISTIC_WRITE);
        if (!name.equals(user.getUsername()) || user.getVerifiedEmail() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EMAIL_CODE_REQUIRED");
        }
        checkPassword(name, user, password);
        return user;
    }

    public User locked(String name) {
        User u=users.findByUsername(name);
        if(u==null) throw invalid();
        em.refresh(u,LockModeType.PESSIMISTIC_WRITE);
        if(!name.equals(u.getUsername()) || u.getVerifiedEmail()==null)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"EMAIL_REQUIRED");
        return u;
    }
    @Transactional
    public UUID start(String name,String purpose,String password,String address) {
        return start(name,purpose,password,address,null);
    }



    @Transactional
    public UUID start(String name,String purpose,String password,String address,String next) {
        codes.requireCodeSecret();
        if(name==null){
            String email=codes.normalize(address);
            var reservation = limits.delivery(email, "reset");
            var user=users.findByVerifiedEmail(email);
            if(user==null) return UUID.randomUUID();
            user=locked(user.getUsername());
            if(!email.equals(user.getVerifiedEmail()))return UUID.randomUUID();
            return issue(user,"reset",email, reservation);
        }
        if(purpose==null)throw invalid();
        if(!Set.of("email","password","delete").contains(purpose))throw invalid();
        User user=locked(name);
        if ("email".equals(purpose) && user.getAppleSubject()!=null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "APPLE_REQUIRED");
        if ("email".equals(purpose)) codes.normalize(address);
        checkPassword(name, user, password);
        if ("password".equals(purpose)) {
            policy.validate(next);
            if (passwords.matches(next, user.getPassword()))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "REUSED_PASSWORD");
        }
        if(purpose.equals("email")){
            String target=codes.normalize(address);
            if(users.existsByVerifiedEmail(target)) throw new ResponseStatusException(HttpStatus.CONFLICT,"EMAIL_USED");
            db.update("delete from auth_proof where account_id=? and purpose='newEmail'",user.getId());
        }
        var reservation = limits.delivery(user.getVerifiedEmail(), purpose);
        return issue(user,purpose,purpose.equals("email")?codes.normalize(address):user.getVerifiedEmail(), reservation);
    }
    // Called after verifying the linked Apple identity, with the account locked.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public UUID startAppleEmail(User user, String address) {
        codes.requireCodeSecret();
        String target = codes.normalize(address);
        if (users.existsByVerifiedEmail(target))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EMAIL_USED");
        var reservation = limits.delivery(target, "email");
        db.update("delete from auth_proof where account_id=? and purpose='email'", user.getId());
        return issue(user, "newEmail", target, reservation);
    }

    private UUID issue(User user,String purpose,String target,AuthLimits.Delivery reservation){
        var id=UUID.randomUUID();
        String code=String.format(Locale.ROOT,"%06d",rng.nextInt(1000000));
        db.update("delete from auth_proof where expires_ms<=? or (account_id=? and purpose=?)",
                System.currentTimeMillis(),user.getId(),purpose);
        db.update("insert into auth_proof values(?,?,?,?,?,?,?,0,false)",id,purpose,user.getId(),target,
                user.getSecurityVersion(),HexFormat.of().formatHex(codes.hash(id,code)),System.currentTimeMillis()+600000);
        String address=purpose.equals("newEmail")?target:user.getVerifiedEmail();
        if(purpose.equals("reset")) mail.sendRecovery(address,code,id,reservation);
        else reservation.send(() -> mail.sendProof(address,code,id,purpose));
        return id;
    }
    @Transactional
    public UUID resendNew(String name,UUID id){
        User user=locked(name);
        var p=read(id,"newEmail",false);
        if(user.getId()!=p.userId()||p.version()!=user.getSecurityVersion())throw invalid();
        var reservation = limits.delivery(p.destination(), "email");
        return issue(user,"newEmail",p.destination(), reservation);
    }
    public record Proof(long userId,String destination,long version,String digest,int attempts){}
    private Proof read(UUID id,String purpose,boolean verified){
        codes.requireCodeSecret();
        var rows=db.query("select * from auth_proof where id=? and purpose=? and expires_ms>? and verified=? for update",
                (r,n)->new Proof(r.getLong("account_id"),r.getString("destination"),r.getLong("version_no"),
                        r.getString("digest"),r.getInt("attempts")),id,purpose,System.currentTimeMillis(),verified);
        if(rows.isEmpty())throw invalid();
        return rows.get(0);
    }
    @Transactional
    public UUID verify(String name,String purpose,UUID id,String code) {
        if (purpose == null || id == null) throw invalid();
        if (name == null) {
            if (!"reset".equals(purpose)) throw invalid();
        } else if (!Set.of("password","email","newEmail","delete").contains(purpose)) {
            throw invalid();
        }
        User user = name == null ? null : locked(name);
        Proof p = read(id, purpose, false);
        if (user != null && (user.getId() != p.userId() || user.getSecurityVersion() != p.version()))
            throw invalid();
        if ("email".equals(purpose) && (user == null || user.getAppleSubject() != null))
            throw invalid();
        if(p.attempts()>=5)throw invalid();
        if(code==null||!code.matches("[0-9]{6}")||!MessageDigest.isEqual(
                HexFormat.of().parseHex(p.digest()),codes.hash(id,code))){
            db.update("update auth_proof set attempts=attempts+1 where id=?",id);
            return null;
        }
        if(purpose.equals("email")){
            var reservation = limits.delivery(p.destination(), "email");
            db.update("delete from auth_proof where id=?",id);
            return issue(user,"newEmail",p.destination(), reservation);
        }
        var token=UUID.randomUUID();
        db.update("update auth_proof set verified=true,digest=?,expires_ms=? where id=?",
                HexFormat.of().formatHex(codes.hash(id,token.toString())),System.currentTimeMillis()+600000,id);
        return token;
    }
    public record Approval(User user,String destination){}
    public Approval consume(String name,String purpose,UUID id,UUID token){
        if(name==null){
            var names=db.queryForList("select username from users join auth_proof p on p.account_id=users.id where p.id=?",String.class,id);
            if(names.isEmpty())throw invalid();
            name=names.get(0);
        }
        var user=locked(name);
        Proof p=read(id,purpose,true);
        if(user.getId()!=p.userId()||user.getSecurityVersion()!=p.version()||token==null||
                !MessageDigest.isEqual(HexFormat.of().parseHex(p.digest()),codes.hash(id,token.toString())))throw invalid();
        db.update("delete from auth_proof where account_id=?",user.getId());
        return new Approval(user,p.destination());
    }
}
