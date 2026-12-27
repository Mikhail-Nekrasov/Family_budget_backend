package fi.haagahelia.accounting.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.*;
import fi.haagahelia.accounting.api.dto.EntryResponse;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class PersonalShareService {
    private final GroupSubscriptionPolicy subscription;
    private final JdbcTemplate jdbc;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final AccountRepository accounts;
    private final GroupAccountAccessRepository access;
    private final GroupAccountOperationPermissionRepository permissions;
    private final SyncCommandService commands;
    private final GroupMetadataHistory history;
    private final JsonMapper json;
    public PersonalShareService(JdbcTemplate jdbc, BudgetGroupRepository groups, GroupMembershipRepository members,
            AccountRepository accounts, GroupAccountAccessRepository access, GroupAccountOperationPermissionRepository permissions,
            SyncCommandService commands, GroupMetadataHistory history, JsonMapper json, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.jdbc=jdbc; this.groups=groups; this.members=members; this.accounts=accounts; this.access=access;
        this.permissions=permissions; this.commands=commands; this.history=history; this.json=json;
    }
    private static void fail(HttpStatus status, String message) { throw new ResponseStatusException(status,message); }
    private BudgetGroup group(Long groupId, User actor, boolean membership, boolean lock) {
        BudgetGroup group=(lock ? groups.findByIdForUpdate(groupId) : groups.findById(groupId))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Group not found"));
        if (membership && !members.existsByGroup_IdAndUser(groupId,actor)) fail(HttpStatus.FORBIDDEN,"Group access denied");
        return group;
    }
    private static Instant instant(java.sql.ResultSet rs,String key) throws java.sql.SQLException {
        var value=rs.getTimestamp(key); return value==null ? null : value.toInstant();
    }
    private static final String READ="""
        SELECT s.*,p.opened_at,p.closed_at,p.revealed_all,
          EXISTS(SELECT 1 FROM group_account_access g WHERE g.group_id=s.group_id AND g.account_id=s.source_account_id) AS access_granted,
          EXISTS(SELECT 1 FROM personal_share_period z WHERE z.share_id=s.id AND z.revealed_all) AS previously_revealed,
          (s.active AND (s.show_balance OR s.owner_id=?) AND a.account_id IS NOT NULL AND EXISTS(SELECT 1 FROM group_membership m WHERE m.group_id=s.group_id AND m.user_id=s.owner_id)) AS visible,
          CASE WHEN s.active AND (s.show_balance OR s.owner_id=?) AND EXISTS(SELECT 1 FROM group_membership m WHERE m.group_id=s.group_id AND m.user_id=s.owner_id) THEN a.amount ELSE NULL END AS visible_balance,
          CASE WHEN s.active THEN a.name ELSE s.account_name END AS display_name,
          CASE WHEN s.active THEN a.icon_key ELSE s.icon_key END AS display_icon,
          CASE WHEN s.active THEN (SELECT p.settings ->> ('account:' || s.account_sync_id || ':color')
            FROM budget_preferences p WHERE p.user_id=s.owner_id) ELSE coalesce(s.retained_color,
              CASE WHEN EXISTS (SELECT 1 FROM erased_account_ref e WHERE e.sync_id=s.account_sync_id) THEN '#365BBC' END)
            END AS display_color, d.hidden AS viewer_hidden, d.archived_at AS viewer_archived_at
        FROM personal_share s LEFT JOIN account a ON a.account_id=s.source_account_id
        LEFT JOIN shared_account_viewer_preference d ON d.account_sync_id=s.account_sync_id AND d.user_id=?
        JOIN LATERAL(SELECT * FROM personal_share_period p WHERE p.share_id=s.id ORDER BY p.id DESC LIMIT 1) p ON TRUE
        """;
    private List<Share> read(Long groupId, Long shareId, Long viewerId) {
        return jdbc.query(READ+" WHERE s.group_id=?"+(shareId==null ? "" : " AND s.id=?")+" ORDER BY s.id",
            (rs,index) -> new Share(rs.getLong("id"),rs.getLong("version"),rs.getObject("source_account_id") == null ? rs.getLong("original_account_id") : rs.getLong("source_account_id"),
                rs.getObject("account_sync_id",UUID.class),rs.getLong("owner_id"),rs.getString("owner_username"),
                rs.getString("display_name"),rs.getString("currency_code"),rs.getString("display_icon"),rs.getString("display_color"),rs.getBoolean("active"), rs.getBoolean("access_granted"),
                rs.getBoolean("visible"),rs.getBigDecimal("visible_balance"),rs.getBoolean("show_balance"),instant(rs,"opened_at"),instant(rs,"closed_at"),
                rs.getBoolean("revealed_all"),rs.getBoolean("previously_revealed"),
                rs.getObject("viewer_hidden") == null ? null
                    : new AccountDisplay(rs.getBoolean("viewer_hidden"), instant(rs,"viewer_archived_at"))),
            shareId==null ? new Object[]{viewerId,viewerId,viewerId,groupId}
                : new Object[]{viewerId,viewerId,viewerId,groupId,shareId});
    }
    private Share share(Long groupId,Long shareId) {
        return read(groupId,shareId,null).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Shared account not found"));
    }
    private record OpenCommand(Long groupId,Long accountId,Open request) {}
    private record CloseCommand(Long groupId,Long shareId) {}
    private ShareAudit auditState(Share share) { return new ShareAudit(share.id(),share.accountSyncId(),share.name(),share.active(),share.openedAt(),share.closedAt(),share.revealedAllInCurrentPeriod()); }
    @Transactional
    public CompletedCommand open(Long groupId,Long accountId,UUID commandId,Open request,User actor) {
        BudgetGroup group=group(groupId,actor,true,true);
        subscription.requireWritable(group);
        Account account=accounts.findById(accountId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Account not found"));
        if (account.getUser()==null || !account.getUser().getId().equals(actor.getId())) fail(HttpStatus.FORBIDDEN,"Only the personal account owner can share it");
        if (account.getArchivedAt() != null) fail(HttpStatus.CONFLICT, "An archived account cannot be shared");
        return commands.execute(actor.getId(),commandId,"GROUP_OPEN_PERSONAL_SHARE",new OpenCommand(groupId,accountId,request),200,() -> {
            var ids=jdbc.queryForList("SELECT id FROM personal_share WHERE group_id=? AND account_sync_id=?",Long.class,groupId,account.getSyncId());
            Share before=ids.isEmpty() ? null : share(groupId,ids.get(0));
            if (before!=null && !Objects.equals(request.expectedVersion(),before.version())) throw new GroupVersionConflictException(before);
            if (before==null && request.expectedVersion()!=null && request.expectedVersion()!=0) fail(HttpStatus.BAD_REQUEST,"Unexpected sharing version");
            if (request.revealAllHistory() && !request.confirmDisclosure()) fail(HttpStatus.BAD_REQUEST,"Confirm that disclosed history cannot be hidden again");
            if (before!=null && before.active() && before.revealedAllInCurrentPeriod() && !request.revealAllHistory()) fail(HttpStatus.CONFLICT,"Disclosed history cannot be hidden again");
            if (access.findAccess(groupId,accountId).isEmpty()) access.saveAndFlush(new GroupAccountAccess(group,account,AccountPermission.READ));
            Long id=jdbc.queryForObject("SELECT id FROM personal_share WHERE group_id=? AND account_sync_id=?",Long.class,groupId,account.getSyncId());
            Share current=share(groupId,id);
            if (request.revealAllHistory() && !current.revealedAllInCurrentPeriod()) jdbc.queryForObject("SELECT reveal_personal_share(?)",Object.class,id);
            if (request.showBalance() != null) {
                updateBalanceVisibility(groupId, id, request.showBalance());
            }
            Share after=share(groupId,id);
            history.record(groupId,actor,"PERSONAL_SHARE_OPEN",id,account.getSyncId(),accountId,before==null ? null : auditState(before),auditState(after));
            return after;
        });
    }
    @Transactional
    public CompletedCommand close(Long groupId,Long shareId,UUID commandId,User actor) {
        group(groupId,actor,false,true); Share before=share(groupId,shareId);
        if (!before.ownerId().equals(actor.getId())) fail(HttpStatus.FORBIDDEN,"Only the personal account owner can close access");
        return commands.execute(actor.getId(),commandId,"GROUP_CLOSE_PERSONAL_SHARE",new CloseCommand(groupId,shareId),200,() -> {
            permissions.deleteForSharedAccount(groupId,before.accountId());
            access.findAccess(groupId,before.accountId()).ifPresent(access::delete); access.flush();
            Share after=share(groupId,shareId);
            history.record(groupId,actor,"PERSONAL_SHARE_CLOSE",shareId,before.accountSyncId(),before.accountId(),auditState(before),auditState(after));
            return after;
        });
    }
    @Transactional
    public Share setBalanceVisibility(Long groupId, Long shareId, Boolean visible, User actor) {
        BudgetGroup currentGroup = group(groupId, actor, true, true);
        Share before = share(groupId, shareId);
        if (!before.ownerId().equals(actor.getId())) fail(HttpStatus.FORBIDDEN, "Only the account owner can change balance visibility");
        if (visible == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Balance visibility is required");
        if (!before.active()) fail(HttpStatus.CONFLICT, "Account access is closed");
        if (visible) subscription.requireWritable(currentGroup);
        updateBalanceVisibility(groupId, shareId, visible);
        return share(groupId, shareId);
    }

    @Transactional
    public AccountDisplay saveViewerDisplay(Long groupId, Long shareId, SaveAccountDisplay request, User actor) {
        group(groupId, actor, true, true);
        Share shared = share(groupId, shareId);
        if (!shared.active() || shared.ownerId().equals(actor.getId())) {
            fail(HttpStatus.FORBIDDEN, "Only a current viewer of a shared account can set its display preferences");
        }
        if (request.hidden() == null || request.archived() == null) {
            fail(HttpStatus.BAD_REQUEST, "Hidden and archived must both be provided");
        }

        String conflict = Boolean.TRUE.equals(request.importLocal()) ? "DO NOTHING" : """
            DO UPDATE SET hidden = EXCLUDED.hidden,
              archived_at = CASE WHEN EXCLUDED.archived_at IS NOT NULL
                THEN COALESCE(shared_account_viewer_preference.archived_at, EXCLUDED.archived_at) ELSE NULL END
            """;
        jdbc.update("""
            INSERT INTO shared_account_viewer_preference (user_id, account_sync_id, hidden, archived_at)
            VALUES (?, ?, ?, CASE WHEN ? THEN statement_timestamp() ELSE NULL END)
            ON CONFLICT (user_id, account_sync_id)
            """ + conflict, actor.getId(), shared.accountSyncId(), request.hidden(), request.archived());
        return jdbc.queryForObject("""
            SELECT hidden, archived_at FROM shared_account_viewer_preference WHERE user_id=? AND account_sync_id=?
            """, (rs, row) -> new AccountDisplay(rs.getBoolean("hidden"), instant(rs, "archived_at")),
            actor.getId(), shared.accountSyncId());
    }

    private void updateBalanceVisibility(Long groupId, Long shareId, boolean visible) {
        jdbc.update("""
            UPDATE personal_share SET show_balance=?, version=version+1
            WHERE id=? AND group_id=? AND show_balance IS DISTINCT FROM ?
            """, visible, shareId, groupId, visible);
    }

    @Transactional(readOnly=true)
    public List<Share> list(Long groupId,User actor) { group(groupId,actor,true,false); return read(groupId,null,actor.getId()); }
    public boolean hasHistory(Long groupId) {
        return jdbc.queryForObject("SELECT count(*) FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id WHERE s.group_id=?",Long.class,groupId)>0;
    }
    public boolean wasShared(Long groupId,UUID accountSyncId) {
        return jdbc.queryForObject("SELECT count(*) FROM personal_share WHERE group_id=? AND account_sync_id=?",Long.class,groupId,accountSyncId)>0;
    }
    public boolean categoryUsed(Long groupId, String defaultKey) {
        return defaultKey != null && jdbc.queryForObject("""
            SELECT count(*) FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id
            WHERE s.group_id=? AND d.entity_type='ENTRY' AND NOT d.deleted AND d.data->>'categoryDefaultKey'=?
            """, Long.class, groupId, defaultKey) > 0;
    }
    private record Stored(String type,UUID syncId,JsonNode data,boolean deleted,long revision) {}
    private JsonNode activeShareAppearance(Share share) {
        if (!share.active()) return json.createObjectNode();
        var rows = jdbc.queryForList("SELECT CAST(settings AS text) FROM budget_preferences WHERE user_id=?",
            String.class, share.ownerId());
        return rows.isEmpty() ? json.createObjectNode() : json.readTree(rows.get(0));
    }

    private ObjectNode sanitized(Long groupId,Share share,Stored row,JsonNode appearance) {
        JsonNode source=row.data(); ObjectNode result=json.createObjectNode();
        for (String key : List.of("id","syncId","version","type","dateTime","description","createdByUserId","recordedAt","lastEditedByUserId")) {
            JsonNode value=source.get(key); if(value!=null) result.set(key,value);
        }
        result.put("currencyCode",share.currencyCode());
        if (row.type().equals("TRANSFER")) {
            boolean outgoing=share.accountSyncId().toString().equals(source.path("fromAccountSyncId").asString());
            result.set("amount",source.get(outgoing ? "amount" : "targetAmount"));
            result.put("direction",outgoing ? "OUTGOING" : "INCOMING"); result.put("counterparty","PERSONAL_ACCOUNT");
        } else {
            for(String key:List.of("title","amount","categoryId","categorySyncId","categoryDefaultKey","categoryName","categoryOwnerUsername")) {
                JsonNode value=source.get(key); if(value!=null) result.set(key,value);
            }
            JsonNode key=source.get("categoryDefaultKey");
            if(key!=null && !key.isNull()) {
                result.remove("categoryOwnerUsername");
                var mapped=jdbc.queryForList("SELECT category_id,sync_id,name,group_name_overrides,group_color,group_icon_key FROM category WHERE group_id=? AND default_key=?",groupId,key.asString());
                result.remove("categoryId"); result.remove("categorySyncId");
                result.put("categoryName",key.asString());
                if(!mapped.isEmpty()) {
                    var c=mapped.get(0); result.put("categorySyncId",c.get("sync_id").toString()); result.put("categoryId",((Number)c.get("category_id")).longValue()); result.put("categoryName",(String)c.get("name"));
                    result.set("categoryNameOverrides",json.readTree(c.get("group_name_overrides").toString()));
                    result.put("categoryColor",(String)c.get("group_color")); result.put("categoryIconKey",(String)c.get("group_icon_key"));
                }
            }
            JsonNode categorySyncId = source.get("categorySyncId");
            if (categorySyncId != null && !categorySyncId.isNull()) {
                String prefix = "category:" + categorySyncId.asString() + ":";
                if (result.path("categoryIconKey").isMissingNode() || result.path("categoryIconKey").isNull())
                    result.put("categoryIconKey", appearance.path(prefix + "icon").asString(null));
                if (result.path("categoryColor").isMissingNode() || result.path("categoryColor").isNull())
                    result.put("categoryColor", appearance.path(prefix + "color").asString(null));
            }
        }
        return result;
    }
    @Transactional(readOnly=true)
    public Operation entryProjection(Long groupId, Long shareId, UUID syncId, User actor) {
        group(groupId,actor,true,false); Share share=share(groupId,shareId);
        var rows=jdbc.query("SELECT * FROM group_disclosed_operation WHERE share_id=? AND entity_type='ENTRY' AND sync_id=?",
            (rs,index)->new Stored("ENTRY",syncId,json.readTree(rs.getString("data")),rs.getBoolean("deleted"),rs.getLong("last_event_id")),shareId,syncId);
        if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Entry is not disclosed to this group");
        Stored row=rows.get(0);
        return new Operation("ENTRY",syncId,row.data().path("version").longValue(),row.revision(),row.deleted(),sanitized(groupId,share,row,activeShareAppearance(share)));
    }

    private static Pageable page(int page,int size) {
        if(page<0 || size<1 || size>100) fail(HttpStatus.BAD_REQUEST,"Invalid page or size"); return PageRequest.of(page,size);
    }
    private Page<Stored> stored(Long shareId,String type,EntryType entryType,boolean deleted,int page,int size) {
        Pageable paging=page(page,size);
        String where=" WHERE share_id=?"+(type==null ? "" : " AND entity_type=?")+(entryType==null ? "" : " AND data->>'type'=?")+(deleted ? "" : " AND NOT deleted");
        var args=new ArrayList<Object>(); args.add(shareId); if(type!=null) args.add(type); if(entryType!=null) args.add(entryType.name());
        Long total=jdbc.queryForObject("SELECT count(*) FROM group_disclosed_operation"+where,Long.class,args.toArray());
        args.add(size); args.add(paging.getOffset());
        var rows=jdbc.query("SELECT * FROM group_disclosed_operation"+where+" ORDER BY data->>'dateTime' DESC NULLS LAST,sync_id LIMIT ? OFFSET ?",
            (rs,i)->new Stored(rs.getString("entity_type"),rs.getObject("sync_id",UUID.class),json.readTree(rs.getString("data")),rs.getBoolean("deleted"),rs.getLong("last_event_id")),args.toArray());
        return new PageImpl<>(rows,paging,total);
    }
    private static final String RETIRED = """
        EXISTS (SELECT 1 FROM erased_account_ref e WHERE e.sync_id=s.account_sync_id)
        AND NOT s.active AND NOT d.deleted AND
        (d.entity_type='ENTRY' OR (d.entity_type='TRANSFER'
          AND EXISTS (SELECT 1 FROM erased_account_ref e WHERE e.sync_id=(d.data->>'fromAccountSyncId')::uuid)
          AND EXISTS (SELECT 1 FROM erased_account_ref e WHERE e.sync_id=(d.data->>'toAccountSyncId')::uuid)))
        """;

    public record Correction(Long version, boolean delete, LocalDateTime dateTime, String description,
            java.math.BigDecimal amount, java.math.BigDecimal targetAmount, String categoryName, String title, UUID categorySyncId) {}

    @Transactional
    public void correct(Long groupId, Long shareId, String type, UUID syncId, Correction change, User actor) {
        var group=group(groupId,actor,true,true);
        subscription.requireWritable(group);
        if (!group.getOwner().getId().equals(actor.getId())) fail(HttpStatus.FORBIDDEN,"Group owner required");
        var rows=jdbc.queryForList("""
            SELECT d.share_id,d.data::text AS payload,s.account_sync_id,s.currency_code
            FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id
            WHERE s.group_id=? AND d.entity_type=? AND d.sync_id=? AND
            """ + RETIRED + " ORDER BY d.share_id FOR UPDATE OF d",groupId,type,syncId);
        if (rows.stream().noneMatch(r -> shareId.equals(r.get("share_id"))))
            fail(HttpStatus.NOT_FOUND,"Retained operation unavailable");
        for (var row:rows) {
            var data=(ObjectNode)json.readTree((String)row.get("payload"));
            long version=data.path("version").asLong(0);
            if (!Objects.equals(change.version(),version)) fail(HttpStatus.CONFLICT,"Reload operation");
            if (!change.delete()) {
                boolean incoming=type.equals("TRANSFER") && row.get("account_sync_id").toString().equals(data.path("toAccountSyncId").asString());
                var amount=incoming ? change.targetAmount() : change.amount();
                int digits=Currency.getInstance((String)row.get("currency_code")).getDefaultFractionDigits();
                if (change.dateTime()==null || amount==null || amount.signum()<=0 || amount.stripTrailingZeros().scale()>digits
                        || amount.compareTo(java.math.BigDecimal.TEN.pow(15))>=0
                        || (change.description()!=null && change.description().length()>1000))
                    fail(HttpStatus.BAD_REQUEST,"Invalid operation");
                data.put("dateTime",change.dateTime().toString());
                data.put("description",change.description());
                data.put(incoming ? "targetAmount" : "amount",amount);
                if (type.equals("ENTRY") && change.title()!=null) {
                    if (change.title().isBlank() || change.title().length()>255)
                        fail(HttpStatus.BAD_REQUEST,"Invalid entry title");
                    data.put("title",change.title().strip());
                }
                if (type.equals("ENTRY") && change.categorySyncId()!=null) {
                    var choices=jdbc.queryForList("""
                        SELECT name,default_key FROM category
                        WHERE sync_id=? AND user_id=? AND type::text=?
                        """,change.categorySyncId(),actor.getId(),data.path("type").asString());
                    if (choices.size()!=1) fail(HttpStatus.BAD_REQUEST,"Invalid category");
                    data.remove(List.of("categoryId","categoryDefaultKey","categoryOwnerUsername"));
                    data.put("categoryName",(String)choices.get(0).get("name"));
                    data.put("categorySyncId",change.categorySyncId().toString());
                    String key=(String)choices.get(0).get("default_key");
                    if (key!=null) data.put("categoryDefaultKey",key);
                } else if (type.equals("ENTRY") && change.categoryName()!=null) {
                    if (change.categoryName().isBlank() || change.categoryName().length()>100)
                        fail(HttpStatus.BAD_REQUEST,"Invalid category");
                    data.remove(List.of("categoryId","categorySyncId","categoryDefaultKey","categoryOwnerUsername"));
                    data.put("categoryName",change.categoryName().strip());
                }
            }
            data.put("version",version+1);
            jdbc.update("UPDATE group_disclosed_operation SET data=?::jsonb,deleted=? WHERE share_id=? AND entity_type=? AND sync_id=?",
                json.writeValueAsString(data),change.delete(),row.get("share_id"),type,syncId);
        }
    }

    @Transactional(readOnly=true)
    public PageResponse<Operation> operations(Long groupId,Long shareId,User actor,boolean includeDeleted,int page,int size) {
        var current=group(groupId,actor,true,false);
        Share share=share(groupId,shareId);
        var appearance=activeShareAppearance(share);
        var pageRows=stored(shareId,null,null,includeDeleted,page,size);
        boolean owner=current.getOwner().getId().equals(actor.getId()) && subscription.response(current).mode().name().equals("ACTIVE");
        Set<UUID> editable=new HashSet<>();
        if (owner && !share.active() && !pageRows.isEmpty()) {
            editable.addAll(jdbc.queryForList("SELECT d.sync_id FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id WHERE s.id=? AND d.sync_id=ANY(?) AND "+RETIRED,
                UUID.class,shareId,pageRows.stream().map(row -> row.syncId()).toArray(UUID[]::new)));
        }
        Long[] authors=pageRows.stream().map(r->r.data().path("createdByUserId").asLong(-1))
            .filter(id->id>0).distinct().toArray(Long[]::new);
        Set<Long> deletedAuthors=authors.length==0 ? Set.of() : new HashSet<>(jdbc.queryForList(
            "SELECT id FROM users WHERE password='!' AND username LIKE 'Deleted-%' AND id=ANY(?)", Long.class,(Object)authors));
        var rows=pageRows.map(r->{
            var data=sanitized(groupId,share,r,appearance);
            if (deletedAuthors.contains(data.path("createdByUserId").asLong(-1))) data.put("createdByUsername","Deleted Account");
            if (editable.contains(r.syncId())) data.put("retainedEditable",true);
            return new Operation(r.type(),r.syncId(),r.data().path("version").longValue(),r.revision(),r.deleted(),data);
        });
        return new PageResponse<>(rows.getContent(),rows.getNumber(),rows.getSize(),rows.getTotalElements(),rows.getTotalPages());
    }
    @Transactional(readOnly=true)
    public Page<EntryResponse> legacyEntries(Long groupId,Long accountId,User actor,EntryType type,int page,int size) {
        group(groupId,actor,true,false);
        var ids=jdbc.queryForList("SELECT id FROM personal_share WHERE group_id=? AND (original_account_id=? OR source_account_id=?)",Long.class,groupId,accountId,accountId);
        if(ids.isEmpty()) fail(HttpStatus.FORBIDDEN,"Account was not shared with this group"); Share share=share(groupId,ids.get(0));
        JsonNode appearance = activeShareAppearance(share);
        return stored(share.id(),"ENTRY",type,false,page,size).map(r->{
            ObjectNode data=sanitized(groupId,share,r,appearance); JsonNode date=data.get("dateTime");
            return new EntryResponse(data.path("id").longValue(),data.path("title").asString(),EntryType.valueOf(data.path("type").asString()),
                data.path("amount").decimalValue(),date==null || date.isNull() ? null : LocalDateTime.parse(date.asString()),data.path("description").asString(),
                share.accountId(),share.name(),data.path("categoryId").longValue(),data.path("categoryName").asString(),r.syncId(),data.path("version").longValue());
        });
    }
}
