package fi.haagahelia.accounting.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.model.MobileRefreshToken;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.MobileRefreshTokenRepository;
import fi.haagahelia.accounting.repository.UserRepository;

@Service
public class MobileRefreshTokenService {

    private final org.springframework.jdbc.core.JdbcTemplate db;
    @Transactional
    public boolean active(String hash,Long user,Instant now){
        var token=tokens.findById(hash).orElse(null);
        if(token==null || !token.getUserId().equals(user) || !token.getExpiresAt().isAfter(now)) return false;
        if(token.getLastSeen().isBefore(now.minusSeconds(60))) token.touch(now);
        return true;
    }
    public Long appleLoginMs(String raw) {
        return tokens.findById(hash(raw)).orElseThrow(MobileRefreshTokenService::invalidToken).getAppleLoginMs();
    }
    public boolean erased(String raw){
        return validFormat(raw) && !db.queryForList("select digest from erased_device where digest=?",hash(raw)).isEmpty();
    }
    public long revision(String name){return users.findByUsername(name).getSecurityVersion();}

    private final SecureRandom random = new SecureRandom();
    private final MobileRefreshTokenRepository tokens;
    private final UserRepository users;

    public MobileRefreshTokenService(org.springframework.jdbc.core.JdbcTemplate db,
            MobileRefreshTokenRepository tokens, UserRepository users) {
        this.db = db;
        this.tokens = tokens;
        this.users = users;
    }

    @Transactional
    public String issue(String username) {
        return issue(username,"Mobile");
    }
    @Transactional
    public String issue(String username,String device) {
        return issue(username, device, null, null);
    }

    @Transactional
    public String issue(String username, String device, java.util.UUID installation, String previousHash) {
        return issue(username,device,installation,previousHash,null);
    }

    @Transactional
    public String issue(String username, String device, java.util.UUID installation, String previousHash, Long appleLoginMs) {
        User user = users.findByUsername(username);
        if (user == null) throw invalidToken();
        Instant now = Instant.now();
        tokens.deleteExpired(now);

        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var stored=new MobileRefreshToken(hash(token), user.getId(), now.plus(Duration.ofDays(30)));
        if(device!=null && !device.isBlank() && device.length()<=100) stored.setDeviceName(device);
        if (installation != null) {
            String key = hash(user.getId() + ":" + installation);
            Long revoked = db.queryForObject("select apple_revoked_at_ms from users where id=? for update", Long.class, user.getId());
            if (appleLoginMs != null && appleLoginMs <= revoked) throw invalidToken();
            stored.setAppleLoginMs(appleLoginMs);
            db.update("delete from mobile_refresh_token where user_id=? and (installation_hash=? or token_hash=?)",
                    user.getId(), key, previousHash);
            stored.setInstallationHash(key);
        }
        tokens.save(stored);
        return token;
    }

    @Transactional(readOnly = true)
    public String resolveUsername(String token) {
        if (!validFormat(token)) throw invalidToken();
        return tokens.findById(hash(token))
                .filter(stored -> stored.getExpiresAt().isAfter(Instant.now()))
                .flatMap(stored -> users.findById(stored.getUserId()))
                .map(user -> java.util.Objects.requireNonNull(user).getUsername())
                .orElseThrow(MobileRefreshTokenService::invalidToken);
    }

    @Transactional
    public void revoke(String token) {
        if (validFormat(token)) tokens.revoke(hash(token));
    }

    public static boolean validFormat(String token) {
        return token != null && token.length() == 43 && token.matches("[A-Za-z0-9_-]+");
    }

    private static ResponseStatusException invalidToken() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired mobile token");
    }

    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
