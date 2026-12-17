package fi.haagahelia.accounting.service;

import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import jakarta.persistence.EntityManager;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class GroupDeletionRecoveryService {
    private static final long MAX_VERSION = 9_007_199_254_740_989L;
    private final JdbcTemplate jdbc;
    private final EntityManager entities;
    private final GroupAuditEventRepository journal;
    private final JsonMapper json;
    private final GroupMetadataHistory metadataHistory;

    public GroupDeletionRecoveryService(JdbcTemplate jdbc, EntityManager entities,
            GroupAuditEventRepository journal, JsonMapper json, GroupMetadataHistory metadataHistory) {
        this.jdbc = jdbc; this.entities = entities; this.journal = journal; this.json = json; this.metadataHistory = metadataHistory;
    }
    public record Deleted(Long groupId, String type, Long id, UUID syncId, long version, String snapshot, JsonNode serverState) {}
    private record Row(UUID syncId, long version, String snapshot) {}
    private static void fail(HttpStatus status, String message) { throw new ResponseStatusException(status, message); }
    private static String table(String type) {
        return switch(type) { case "ACCOUNT" -> "account"; case "CATEGORY" -> "category"; case "ENTRY" -> "entry"; case "TRANSFER" -> "transfer"; default -> throw new IllegalArgumentException("Unknown entity type"); };
    }
    private static String idColumn(String type) { return switch(type) { case "ACCOUNT" -> "account_id"; case "CATEGORY" -> "category_id"; default -> "id"; }; }
    private boolean exists(String type, Long id) {
        if (id == null) return true; // Required references are validated by the financial service.
        return jdbc.queryForObject("SELECT count(*) FROM " + table(type) + " WHERE " + idColumn(type) + "=?", Long.class, id) > 0;
    }
    private Row row(Long groupId, String type, Long id) {
        return jdbc.query("SELECT sync_id, version, snapshot::text FROM group_deleted_entity WHERE group_id=? AND entity_type=? AND entity_id=? AND NOT restored FOR UPDATE",
            (rs, index) -> new Row(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3)), groupId, type, id)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deleted " + type.toLowerCase(Locale.ROOT) + " has no saved state in this group"));
    }
    public boolean identityWasDeleted(String type, UUID syncId) {
        return jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity WHERE entity_type=? AND sync_id=?", Long.class, type, syncId) > 0;
    }
    public Deleted deletedOperation(Long groupId, String type, Long id, Long expectedVersion, boolean editing) {
        if (expectedVersion == null || expectedVersion < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected version is required");
        Row row = row(groupId, type, id);
        var event = journal.findFirstByGroup_IdAndActionAndEntityIdOrderByIdDesc(groupId, type + "_DELETE", id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.GONE, "Deleted operation has no reliable financial history"));
        JsonNode state = json.readTree(event.getBeforeState());
        if (!event.getEntitySyncId().equals(row.syncId()) || state.path("version").longValue() != row.version()) {
            fail(HttpStatus.GONE, "Deleted operation history does not match its saved state");
        }
        if ((editing && expectedVersion != row.version()) || (!editing && expectedVersion > row.version())) {
            throw new GroupVersionConflictException(state, true);
        }
        if (editing && row.version() >= MAX_VERSION) fail(HttpStatus.CONFLICT, "Operation version cannot be restored safely");
        return new Deleted(groupId, type, id, row.syncId(), row.version(), row.snapshot(), state);
    }
    public Deleted deletedMetadata(Long groupId, String type, Long id, Long expectedVersion, boolean editing) {
        if (!Set.of("ACCOUNT", "CATEGORY").contains(type)) throw new IllegalArgumentException("Metadata type is required");
        if (expectedVersion == null || expectedVersion < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected version is required");
        Row row = row(groupId, type, id);
        JsonNode node = json.readTree(row.snapshot());
        JsonNode state;
        if ("ACCOUNT".equals(type)) {
            var archived = string(node, "archived_at");
            state = json.valueToTree(new fi.haagahelia.accounting.api.dto.GroupFinanceDtos.AccountState(id, row.syncId(), row.version(),
                string(node, "name"), node.path("amount").decimalValue(), string(node, "currency_code"),
                node.path("opening_balance").decimalValue(), string(node, "description"), string(node, "icon_key"),
                archived == null ? null : java.time.OffsetDateTime.parse(archived).toInstant(), string(node, "group_color")));
        } else {
            var names = string(node, "group_name_overrides");
            state = json.valueToTree(new fi.haagahelia.accounting.api.dto.GroupFinanceDtos.CategoryState(id, row.syncId(), row.version(),
                string(node, "name"), EntryType.valueOf(string(node, "type")), string(node, "default_key"),
                names == null ? Map.of() : new GroupCategoryNamesConverter().convertToEntityAttribute(names),
                string(node, "group_color"), string(node, "group_icon_key")));
        }
        if ((editing && expectedVersion != row.version()) || (!editing && expectedVersion > row.version())) {
            throw new GroupVersionConflictException(state, true);
        }
        if (editing && row.version() >= MAX_VERSION) fail(HttpStatus.CONFLICT, "Metadata version cannot be restored safely");
        return new Deleted(groupId, type, id, row.syncId(), row.version(), row.snapshot(), state);
    }
    private static String string(JsonNode node, String key) {
        JsonNode value = node.get(key); return value == null || value.isNull() ? null : value.asString();
    }
    public Object restoreMetadata(Deleted deleted) {
        entities.flush(); entities.clear();
        if ("ACCOUNT".equals(deleted.type())) {
            restoreAccount(deleted.groupId(), deleted.id()); return entities.find(Account.class, deleted.id());
        }
        if ("CATEGORY".equals(deleted.type())) {
            restoreCategory(deleted.groupId(), deleted.id()); return entities.find(Category.class, deleted.id());
        }
        throw new IllegalArgumentException("Metadata type is required");
    }

    public void prepareDependencies(Long groupId, List<Long> accountIds, Long categoryId, User actor) {
        boolean missing = accountIds.stream().anyMatch(id -> !exists("ACCOUNT", id)) || !exists("CATEGORY", categoryId);
        if (!missing) return;
        entities.flush(); entities.clear();
        for (Long id : accountIds) if (!exists("ACCOUNT", id)) {
            var deleted = deletedMetadata(groupId, "ACCOUNT", id, row(groupId, "ACCOUNT", id).version(), true);
            restoreAccount(groupId, id); Account account = entities.find(Account.class, id);
            metadataHistory.record(groupId, actor, "ACCOUNT_RESTORE", id, account.getSyncId(), id,
                deleted.serverState(), GroupMetadataStates.account(account));
        }
        if (!exists("CATEGORY", categoryId)) {
            var deleted = deletedMetadata(groupId, "CATEGORY", categoryId, row(groupId, "CATEGORY", categoryId).version(), true);
            restoreCategory(groupId, categoryId); Category category = entities.find(Category.class, categoryId);
            metadataHistory.record(groupId, actor, "CATEGORY_RESTORE", categoryId, category.getSyncId(), null,
                deleted.serverState(), GroupMetadataStates.category(category));
        }
    }
    private void restored(Long groupId, String type, Long id) {
        jdbc.update("UPDATE group_deleted_entity SET restored=TRUE WHERE group_id=? AND entity_type=? AND entity_id=?", groupId, type, id);
    }
    private void restoreAccount(Long groupId, Long id) {
        Row row = row(groupId, "ACCOUNT", id);
        if (row.version() >= MAX_VERSION) fail(HttpStatus.CONFLICT, "Account version cannot be restored safely");
        jdbc.update("""
            INSERT INTO account(account_id, sync_id, version, name, amount, description, currency_code,
                icon_key, archived_at, user_id, group_id, opening_balance, group_color)
            SELECT account_id, sync_id, version+1, name, amount, description, currency_code,
                icon_key, archived_at, NULL, group_id, opening_balance, group_color
            FROM jsonb_populate_record(NULL::account, CAST(? AS jsonb))
            """, row.snapshot());
        // Rejoining creates a new membership. Old membership-specific grants cannot follow it.
        jdbc.update("""
            INSERT INTO group_account_operation_permission(membership_id, account_id, own_operations, other_operations)
            SELECT m.id, ?, p.own_operations, p.other_operations
            FROM jsonb_to_recordset(CAST(? AS jsonb)->'operation_permissions')
                AS p(membership_id BIGINT, own_operations BOOLEAN, other_operations BOOLEAN)
            JOIN group_membership m ON m.id=p.membership_id AND m.group_id=?
            """, id, row.snapshot(), groupId);
        restored(groupId, "ACCOUNT", id);
    }
    private void restoreCategory(Long groupId, Long id) {
        Row row = row(groupId, "CATEGORY", id);
        if (row.version() >= MAX_VERSION) fail(HttpStatus.CONFLICT, "Category version cannot be restored safely");
        jdbc.update("""
            INSERT INTO category(category_id, sync_id, version, name, type, user_id, group_id, default_key, group_color, group_icon_key, group_name_overrides)
            SELECT category_id, sync_id, version+1, name, type, NULL, group_id, default_key, group_color, group_icon_key, COALESCE(group_name_overrides, '{}')
            FROM jsonb_populate_record(NULL::category, CAST(? AS jsonb))
            """, row.snapshot());
        restored(groupId, "CATEGORY", id);
    }
    public Entry restoreEntry(Deleted deleted, User actor) {
        entities.flush(); entities.clear();
        JsonNode snapshot = json.readTree(deleted.snapshot());
        prepareDependencies(deleted.groupId(), List.of(snapshot.path("account_id").longValue()), snapshot.path("category_id").longValue(), actor);
        jdbc.update("""
            INSERT INTO entry(id, sync_id, version, title, type, amount, date_time, description,
                account_id, category_id, user_id, group_id, created_by, recorded_at, last_edited_by)
            SELECT id, sync_id, version, title, type, amount, date_time, description,
                account_id, category_id, NULL, group_id, created_by, recorded_at, last_edited_by
            FROM jsonb_populate_record(NULL::entry, CAST(? AS jsonb))
            """, deleted.snapshot());
        return entities.find(Entry.class, deleted.id());
    }
    public Transfer restoreTransfer(Deleted deleted, User actor) {
        entities.flush(); entities.clear();
        JsonNode snapshot = json.readTree(deleted.snapshot());
        prepareDependencies(deleted.groupId(), List.of(snapshot.path("from_account_id").longValue(), snapshot.path("to_account_id").longValue()), null, actor);
        jdbc.update("""
            INSERT INTO transfer(id, sync_id, version, from_account_id, to_account_id, amount,
                target_amount, source_currency_code, target_currency_code, date_time, description, group_id, created_by, recorded_at)
            SELECT id, sync_id, version, from_account_id, to_account_id, amount,
                target_amount, source_currency_code, target_currency_code, date_time, description, group_id, created_by, recorded_at
            FROM jsonb_populate_record(NULL::transfer, CAST(? AS jsonb))
            """, deleted.snapshot());
        return entities.find(Transfer.class, deleted.id());
    }
    public void finish(Deleted deleted, Object operation, Long currentVersion) {
        entities.flush();
        if (currentVersion.equals(deleted.version())) {
            jdbc.update("UPDATE " + table(deleted.type()) + " SET version=? WHERE id=? AND group_id=? AND version=?",
                deleted.version()+1, deleted.id(), deleted.groupId(), deleted.version());
            entities.refresh(operation);
        }
        restored(deleted.groupId(), deleted.type(), deleted.id());
    }
}
