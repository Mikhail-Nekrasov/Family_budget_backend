package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import java.security.*;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
@lombok.RequiredArgsConstructor
public class InviteLinks {
    private final JdbcTemplate db;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final GroupInvitationRepository invitations;
    private final GroupSubscriptionPolicy policy;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long WEEK = 604800000L;

    public record Link(long id, long expires, String username, Long applicant, String groupName,
                       String invitedBy, String iconKey, String iconColor) {}
    public record Created(String url, long expires) {}
    public record Preview(long groupId, String name, boolean member, String invitedBy,
                          String iconKey, String iconColor, long expires) {}

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Invitation unavailable");
    }

    private static String digest(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw invalid();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private BudgetGroup owned(long id, User actor) {
        BudgetGroup group = groups.findByIdForUpdate(id).orElseThrow(InviteLinks::invalid);
        if (!group.getOwner().getId().equals(actor.getId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        GroupLifecycleService.requireActive(group);
        return group;
    }

    public List<Link> list(long id, User actor) {
        BudgetGroup group = owned(id, actor);
        return db.query("""
            select l.id, l.expires_ms, u.username, l.applicant from group_invite_link l
            left join users u on u.id=l.applicant
            where l.group_id=? and l.owner_id=? and l.expires_ms>?
            order by l.applicant is null, l.id desc
            """, (rs,n) -> new Link(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getObject(4,Long.class),
                group.getName(), actor.getUsername(), group.getIconKey(), group.getIconColor()),
            id,actor.getId(),System.currentTimeMillis());
    }

    public Created create(long id, User actor) {
        policy.requireWritable(owned(id,actor));
        long now = System.currentTimeMillis();
        db.update("delete from group_invite_link where expires_ms<=?",now);
        if (db.queryForObject("select count(*) from group_invite_link where group_id=?",Integer.class,id)>=10)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Link limit");
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        db.update("insert into group_invite_link(group_id,owner_id,digest,expires_ms) values(?,?,?,?)",
            id,actor.getId(),digest(token),now+WEEK);
        return new Created("https://pandabudget.app/invite#"+token,now+WEEK);
    }

    public Preview open(String token, User actor, boolean submit) {
        String hash = digest(token);
        Long id = db.queryForList("select group_id from group_invite_link where digest=?",Long.class,hash)
            .stream().findFirst().orElseThrow(InviteLinks::invalid);
        BudgetGroup group = groups.findByIdForUpdate(id).orElseThrow(InviteLinks::invalid);
        policy.requireWritable(group);
        long now = System.currentTimeMillis();
        long expires = db.queryForList("""
            select expires_ms from group_invite_link where digest=? and group_id=? and owner_id=? and expires_ms>?
            """,Long.class,hash,id,group.getOwner().getId(),now)
            .stream().findFirst().orElseThrow(InviteLinks::invalid);
        boolean member = members.existsByGroup_IdAndUser(id,actor);
        if (submit && !member) {
            db.update("delete from group_invite_link where group_id=? and expires_ms<=?",id,now);
            if (invitations.existsByGroup_IdAndInvitedUser(id,actor) ||
                db.queryForObject("select count(*) from group_invite_link where group_id=? and applicant=?",
                    Integer.class,id,actor.getId())>0)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Invitation already pending");
            if (db.update("update group_invite_link set applicant=?,digest=null where digest=? and expires_ms>?",
                    actor.getId(),hash,System.currentTimeMillis())!=1) throw invalid();
        }
        return new Preview(id, group.getName(), member, group.getOwner().getUsername(),
            group.getIconKey(), group.getIconColor(), expires);
    }

    public void decide(long id, long link, User actor, boolean approve, Long applicant) {
        BudgetGroup group = owned(id,actor);
        // Bind the decision to the exact state the owner saw.
        Long current = db.query("""
            select applicant from group_invite_link where group_id=? and owner_id=? and id=? and expires_ms>?
            """,rs -> {
                if (!rs.next()) throw invalid();
                return rs.getObject(1,Long.class);
            },id,actor.getId(),link,System.currentTimeMillis());
        if (!Objects.equals(current,applicant)) throw invalid();
        if (approve) {
            policy.requireWritable(group);
            if (current==null) throw invalid();
            User user = users.findById(current).orElseThrow(InviteLinks::invalid);
            if (!members.existsByGroup_IdAndUser(id,user)) members.save(new GroupMembership(group,user));
            db.update("delete from group_invitation where group_id=? and invited_user_id=?",id,current);
        }
        db.update("delete from group_invite_link where id=?",link);
    }
    private final UserRepository users;
}
