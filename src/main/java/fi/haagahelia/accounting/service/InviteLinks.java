package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.api.dto.GroupInvitationResponse;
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
    private final UserAvatars avatars;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final GroupInvitationRepository invitations;
    private final GroupSubscriptionPolicy policy;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long WEEK = 604800000L;

    public record Link(long id, long expires, String username, Long applicant, String groupName,
                       String invitedBy, String iconKey, String iconColor) {}
    public record Inbox(List<GroupInvitationResponse> invitations, List<OwnedLink> links) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Inbox inbox(User actor) {
        var received = db.query("""
            SELECT i.id, g.id, g.name, u.username, i.created_at, g.description, count(m.id),
                   g.icon_key, g.icon_color, u.id
            FROM group_invitation i
            JOIN budget_group g ON g.id=i.group_id
            JOIN users u ON u.id=i.invited_by_id
            LEFT JOIN group_membership m ON m.group_id=g.id
            WHERE i.invited_user_id=?
            GROUP BY i.id, g.id, g.name, u.username, i.created_at, g.description, g.icon_key, g.icon_color, u.id
            ORDER BY i.created_at DESC, i.id DESC
            """, (rs,n) -> new GroupInvitationResponse(rs.getLong(1), rs.getLong(2), rs.getString(3),
                actor.getUsername(), rs.getString(4), rs.getObject(5, java.time.LocalDateTime.class),
                rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9),
                GroupInvitationResponse.avatarIndex(rs.getLong(10))), actor.getId());
        return new Inbox(received, ownedLinks(actor));
    }

    public record OwnedLink(long groupId, Link link) {}

    @Transactional(readOnly = true)
    public List<OwnedLink> ownedLinks(User actor) {
        return db.query("""
            SELECT l.group_id, l.id, l.expires_ms, u.username, l.applicant, g.name, g.icon_key, g.icon_color
            FROM group_invite_link l
            JOIN budget_group g ON g.id=l.group_id AND g.owner_id=l.owner_id
            LEFT JOIN users u ON u.id=l.applicant
            WHERE l.owner_id=? AND g.archived_at IS NULL AND l.expires_ms>?
            ORDER BY l.id DESC
            """, (rs,n) -> new OwnedLink(rs.getLong(1), new Link(rs.getLong(2), rs.getLong(3),
                rs.getString(4), rs.getObject(5, Long.class), rs.getString(6), actor.getUsername(),
                rs.getString(7), rs.getString(8))), actor.getId(), System.currentTimeMillis());
    }

    public record Created(String url, long expires) {}
    public record Preview(long groupId, String name, boolean member, String invitedBy,
                          String iconKey, String iconColor, long expires, int invitedByAvatarIndex, String invitedByPhoto) {}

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
            group.getIconKey(), group.getIconColor(), expires,
            GroupInvitationResponse.avatarIndex(group.getOwner().getId()), avatars.preview(group.getOwner().getId()));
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
