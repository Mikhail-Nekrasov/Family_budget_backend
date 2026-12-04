package fi.haagahelia.accounting.service;

import java.util.HashSet;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.json.JsonMapper;

@Service
public class GroupOrderService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public GroupOrderService(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public GroupOrder list(Long userId) {
        return new GroupOrder(read(userId, false), read(userId, true));
    }

    @Transactional
    public GroupOrder save(Long userId, boolean archived, List<Long> groupIds) {
        if (groupIds == null || groupIds.stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(groupIds).size() != groupIds.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid group order");
        }
        var available = jdbc.queryForList("""
            SELECT g.id FROM group_membership m JOIN budget_group g ON g.id = m.group_id
            WHERE m.user_id = ? AND (g.archived_at IS NOT NULL) = ?
            """, Long.class, userId, archived);
        if (!new HashSet<>(available).equals(new HashSet<>(groupIds))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The group list changed");
        }
        jdbc.update("""
            INSERT INTO user_group_order (user_id, archived, group_ids) VALUES (?, ?, CAST(? AS JSONB))
            ON CONFLICT (user_id, archived) DO UPDATE SET group_ids = EXCLUDED.group_ids
            """, userId, archived, json.writeValueAsString(groupIds));
        return list(userId);
    }

    private List<Long> read(Long userId, boolean archived) {
        return jdbc.queryForList("""
            SELECT g.id
            FROM user_group_order o
            CROSS JOIN LATERAL jsonb_array_elements_text(o.group_ids) WITH ORDINALITY AS item(id, position)
            JOIN budget_group g ON g.id = CAST(item.id AS BIGINT)
            JOIN group_membership m ON m.group_id = g.id AND m.user_id = o.user_id
            WHERE o.user_id = ? AND o.archived = ? AND (g.archived_at IS NOT NULL) = ?
            ORDER BY item.position
            """, Long.class, userId, archived, archived);
    }

    public record GroupOrder(List<Long> active, List<Long> archived) {}
}
