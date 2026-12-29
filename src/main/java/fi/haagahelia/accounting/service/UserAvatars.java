package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.model.User;
import java.io.IOException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@lombok.RequiredArgsConstructor
public class UserAvatars {
    private final JdbcTemplate db;

    // Invitations expose an invitation key, never the sender's internal ID.
    private static final String VISIBLE = """
        SELECT DISTINCT a.version, a.user_id AS ref, 'u' AS kind FROM user_avatars a
        WHERE a.user_id=? OR a.user_id IN (
            SELECT peer.user_id FROM group_membership mine
            JOIN group_membership peer ON peer.group_id=mine.group_id
            JOIN budget_group g ON g.id=mine.group_id
            WHERE mine.user_id=? AND g.archived_at IS NULL
        )
        UNION ALL
        SELECT a.version, l.id AS ref, 'r' AS kind FROM group_invite_link l
        JOIN user_avatars a ON a.user_id=l.applicant
        JOIN budget_group g ON g.id=l.group_id
        WHERE l.owner_id=? AND g.owner_id=l.owner_id AND g.archived_at IS NULL AND l.expires_ms>?
        UNION ALL
        SELECT a.version, i.id AS ref, 'i' AS kind FROM user_avatars a
        JOIN group_invitation i ON i.invited_by_id=a.user_id
        JOIN budget_group g ON g.id=i.group_id
        WHERE i.invited_user_id=? AND g.archived_at IS NULL
        """;

    public Map<String,String> versions(long id) {
        Map<String,String> result = new HashMap<>();
        db.query(VISIBLE, rs -> {
            result.put(rs.getString(3) + rs.getLong(2), rs.getString(1));
        }, id, id, id, System.currentTimeMillis(), id);
        return result;
    }

    public Map<String,String> images(long id, List<UUID> versions) {
        if (versions.isEmpty() || versions.size() > 12) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var args = new ArrayList<Object>(List.of(id, id, id, System.currentTimeMillis(), id));
        args.addAll(versions);
        String sql = "SELECT version,image FROM user_avatars WHERE version IN (SELECT v.version FROM ("
            + VISIBLE + ") v) AND version IN (" + String.join(",", Collections.nCopies(versions.size(), "?")) + ")";
        Map<String,String> result = new HashMap<>();
        db.query(sql, rs -> {
            result.put(rs.getString(1), Base64.getEncoder().encodeToString(rs.getBytes(2)));
        }, args.toArray());
        return result;
    }

    // Only called inside the validated invitation transaction.
    String preview(long owner) {
        return db.query("SELECT image FROM user_avatars WHERE user_id=?",
            (rs,n) -> Base64.getEncoder().encodeToString(rs.getBytes(1)), owner)
            .stream().findFirst().orElse(null);
    }

    @Transactional
    public Map<String,String> change(User actor, String expected, String encoded) {
        long id = actor.getId();
        byte[] jpeg;
        try { jpeg = encoded == null ? null : AvatarJpeg.normalize(encoded); }
        catch (IOException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String name = db.queryForObject("SELECT username FROM users WHERE id=? FOR UPDATE", String.class, id);
        if (!actor.getUsername().equals(name)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String current = db.queryForList("SELECT version FROM user_avatars WHERE user_id=?", UUID.class, id)
            .stream().map(value -> Objects.requireNonNull(value).toString()).findFirst().orElse("none");
        if (!current.equals(expected)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (jpeg == null) {
            db.update("DELETE FROM user_avatars WHERE user_id=?", id);
            return Map.of();
        }
        UUID version = UUID.randomUUID();
        if (current.equals("none")) {
            db.update("INSERT INTO user_avatars(user_id,image,version) VALUES(?,?,?)", id, jpeg, version);
        } else {
            db.update("UPDATE user_avatars SET image=?,version=?,updated_at=CURRENT_TIMESTAMP WHERE user_id=?",
                jpeg, version, id);
        }
        return Map.of("version", version.toString(), "image", Base64.getEncoder().encodeToString(jpeg));
    }
}
