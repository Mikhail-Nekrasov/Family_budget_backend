package fi.haagahelia.accounting.service;

import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.model.User;

@Service
public class PersonalEventTimeQueryService {
    private final JdbcTemplate jdbc;
    public PersonalEventTimeQueryService(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public record CreationTime(String entityType, UUID syncId, Instant createdAt) {}
    @Transactional(readOnly=true)
    public CreationTime get(String type, UUID syncId, User actor) {
        if(!type.equals("ENTRY") && !type.equals("TRANSFER"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected ENTRY or TRANSFER");
        var rows=findOwned(jdbc,type,syncId,actor.getId());
        if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Personal operation not found");
        return rows.get(0);
    }
    static java.util.List<CreationTime> findOwned(JdbcTemplate jdbc, String type, UUID syncId, Long ownerId) {
        return jdbc.query("""
            SELECT o.created_at FROM personal_event_origin o WHERE o.entity_type=? AND o.sync_id=? AND (
              (o.entity_type='ENTRY' AND EXISTS(SELECT 1 FROM entry e WHERE e.sync_id=o.sync_id AND e.user_id=?))
              OR (o.entity_type='TRANSFER' AND EXISTS(SELECT 1 FROM transfer t JOIN account a ON a.account_id=t.from_account_id
                  WHERE t.sync_id=o.sync_id AND t.group_id IS NULL AND a.user_id=?))
              OR EXISTS(SELECT 1 FROM sync_tombstone z WHERE z.entity_type=o.entity_type AND z.sync_id=o.sync_id AND z.user_id=?))
            """, (rs,i)->{ var value=rs.getTimestamp("created_at"); return new CreationTime(type,syncId,value==null?null:value.toInstant()); },
            type,syncId,ownerId,ownerId,ownerId);
    }

}
