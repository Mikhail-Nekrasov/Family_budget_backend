package fi.haagahelia.accounting.service;

import java.util.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.EntryState;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class CrossBudgetEntryMoveService {
    private final CrossBudgetAccessService access;
    private final EntryRepository entries;
    private final CategoryRepository categories;
    private final PersonalShareService shares;
    private final SharedEntryService shared;
    private final GroupOperationPermissionService permissions;
    private final SyncCommandService commands;
    private final GroupAuditEventRepository journal;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    public CrossBudgetEntryMoveService(CrossBudgetAccessService access,EntryRepository entries,CategoryRepository categories,
            PersonalShareService shares,SharedEntryService shared,SyncCommandService commands,GroupAuditEventRepository journal,JdbcTemplate jdbc,JsonMapper json,GroupOperationPermissionService permissions) {
        this.access=access; this.entries=entries; this.categories=categories; this.shares=shares; this.shared=shared; this.commands=commands; this.journal=journal; this.jdbc=jdbc; this.json=json; this.permissions=permissions;
    }
    private static void fail(HttpStatus status,String message) { throw new ResponseStatusException(status,message); }
    private Long shareId(Long groupId,Account a) {
        var ids=jdbc.queryForList("SELECT id FROM personal_share WHERE group_id=? AND account_sync_id=? AND active",Long.class,groupId,a.getSyncId());
        return ids.isEmpty()?null:ids.get(0);
    }
    private JsonNode groupState(Long groupId,Entry entry,User actor) {
        if(CrossBudgetAccessService.ownedGroup(entry.getAccount(),groupId)) return json.valueToTree(state(entry));
        Long share=shareId(groupId,entry.getAccount());
        if(share!=null) {
            try { return shares.entryProjection(groupId,share,entry.getSyncId(),actor).data(); }
            catch(ResponseStatusException denied) { if(denied.getStatusCode().value()!=404) throw denied; }
        }
        return json.valueToTree(Map.of("syncId",entry.getSyncId(),"scope","PERSONAL_ACCOUNT"));
    }
    private EntryState state(Entry e) {
        return new EntryState(e.getId(),e.getSyncId(),e.getVersion(),e.getTitle(),e.getType(),e.getAmount(),e.getDateTime(),e.getDescription(),
            e.getAccount().getAccount_id(),e.getAccount().getName(),e.getAccount().getCurrencyCode(),e.getCategory().getCategory_id(),e.getCategory().getName(),
            e.getCreatedBy()==null?null:e.getCreatedBy().getId(),e.getCreatedBy()==null?null:e.getCreatedBy().getUsername(),e.getRecordedAt(),e.getLastEditedBy()==null?null:e.getLastEditedBy().getId());
    }
    private void visibleSource(Long groupId,Entry e,User actor) {
        if(CrossBudgetAccessService.ownedGroup(e.getAccount(),groupId) || CrossBudgetAccessService.personalOwner(e.getAccount(),actor)) return;
        Long share=shareId(groupId,e.getAccount()); if(share==null) fail(HttpStatus.FORBIDDEN,"Source account is unavailable");
        var projection=shares.entryProjection(groupId,share,e.getSyncId(),actor); JsonNode p=projection.data();
        if(projection.deleted()) fail(HttpStatus.NOT_FOUND,"Entry is no longer disclosed");
        boolean equal=p.path("title").asString().equals(e.getTitle()) && p.path("type").asString().equals(e.getType().name())
            && p.path("amount").decimalValue().compareTo(e.getAmount())==0 && java.time.LocalDateTime.parse(p.path("dateTime").asString()).equals(e.getDateTime())
            && Objects.equals(p.path("description").isNull()?null:p.path("description").asString(),e.getDescription());
        if(!equal) fail(HttpStatus.CONFLICT,"The source contains private changes; its owner must confirm the move");
    }
    private Category targetCategory(BudgetGroup group,Account target,Move request,EntryType type,User actor) {
        if(request.categoryId()!=null && request.defaultKey()!=null) fail(HttpStatus.BAD_REQUEST,"Choose only one target category");
        if(target.getGroup()!=null) {
            var choices=categories.findGroupCategories(group.getId());
            return choices.stream().filter(c->c.getType()==type && (request.categoryId()!=null && request.categoryId().equals(c.getCategory_id())
                    || request.categoryId()==null && request.defaultKey()!=null && request.defaultKey().equals(c.getDefaultKey())))
                .findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a category in the target group budget"));
        }
        return shared.targetCategory(group,target,shareId(group.getId(),target),request.categoryId(),request.defaultKey(),type,actor);
    }
    private static BigDecimal signed(Entry e) { return e.getType()==EntryType.INCOME?e.getAmount():e.getAmount().negate(); }
    private void adjust(Account a,BigDecimal delta) {
        BigDecimal value=a.getAmount().add(delta);
        if(value.stripTrailingZeros().precision()-value.stripTrailingZeros().scale()>36) fail(HttpStatus.BAD_REQUEST,"Balance exceeds supported range");
        a.setAmount(value);
    }
    private boolean availableInGroup(Long groupId, Account account) {
        return CrossBudgetAccessService.ownedGroup(account, groupId) || shareId(groupId, account) != null;
    }

    private boolean acceptsDate(Long groupId, Account target, Instant date) {
        if (CrossBudgetAccessService.ownedGroup(target, groupId)) return true;
        Long share = shareId(groupId, target);
        return share != null && Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT personal_share_covers_instant(?, ?)", Boolean.class, share, date.atOffset(ZoneOffset.UTC)));
    }

    public record MoveTarget(UUID accountSyncId, boolean availableOnDate) {}

    @Transactional
    public List<UUID> targets(Long groupId, UUID syncId, Instant date, User actor) {
        return targetOptions(groupId, syncId, date, actor, null).stream()
            .filter(target -> java.util.Objects.requireNonNull(target).availableOnDate()).map(target -> java.util.Objects.requireNonNull(target).accountSyncId()).toList();
    }

    // Lock both memberships in the same order even for simultaneous opposite moves.
    private BudgetGroup lockGroups(Long source, Long target, User actor) {
        if (source < target) access.group(source,actor,true);
        BudgetGroup group=access.group(target,actor,true);
        if (source > target) access.group(source,actor,true);
        return group;
    }

    private void checkSource(Long source, Entry entry, User actor) {
        Account from=entry.getAccount();
        if (!CrossBudgetAccessService.personalOwner(from,actor) && !availableInGroup(source,from))
            fail(HttpStatus.FORBIDDEN,"Source account is unavailable");
        access.write(source,from,entry.getCreatedBy(),actor,false);
        visibleSource(source,entry,actor);
    }

    @Transactional
    public List<MoveTarget> targetOptions(Long groupId, UUID syncId, Instant date, User actor, Long sourceGroupId) {
        Long source=sourceGroupId==null ? groupId : sourceGroupId;
        lockGroups(source,groupId,actor);
        Entry entry = entries.findBySyncId(syncId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Account from = entry.getAccount();
        checkSource(source,entry,actor);
        boolean own = isAuthor(entry, actor);
        var ids = jdbc.queryForList("""
            SELECT account_id FROM account WHERE archived_at IS NULL AND account_id <> ?
            AND (group_id = ? OR (user_id = ?) OR account_id IN (
                SELECT source_account_id FROM personal_share WHERE group_id = ? AND active
            ))
            """, Long.class, from.getAccount_id(), groupId, actor.getId(), groupId);
        List<MoveTarget> result = new ArrayList<>();
        for (Long id : ids) {
            Account target = access.account(id);
            if (CrossBudgetAccessService.personalOwner(target, actor)) {
                result.add(new MoveTarget(target.getSyncId(), true));
                continue;
            }
            var rights = permissions.getMyPermissions(groupId, id, actor);
            if (own ? rights.ownOperations() : rights.otherOperations()) {
                result.add(new MoveTarget(target.getSyncId(), acceptsDate(groupId, target, date)));
            }
        }
        return result;
    }

    private static boolean isAuthor(Entry entry, User actor) {
        return entry.getCreatedBy() != null && actor.getId().equals(entry.getCreatedBy().getId());
    }

    private record Key(Long groupId,UUID syncId,Move request) {}
    @Transactional
    public CompletedCommand move(Long groupId,UUID syncId,UUID commandId,Move request,User actor) {
        return move(groupId,syncId,commandId,request,actor,null);
    }
    @Transactional
    public CompletedCommand move(Long groupId,UUID syncId,UUID commandId,Move request,User actor,Long sourceGroupId) {
        Long source=sourceGroupId==null ? groupId : sourceGroupId;
        BudgetGroup group=lockGroups(source,groupId,actor);
        return commands.execute(actor.getId(),commandId,"GROUP_MOVE_ENTRY",source.equals(groupId) ? new Key(groupId,syncId,request) : List.of(source,new Key(groupId,syncId,request)),200,()->{
            Entry entry=entries.findBySyncId(syncId).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Entry not found"));
            Account from=entry.getAccount(),to=access.account(request.targetAccountId());
            checkSource(source,entry,actor);
            boolean personalTarget=CrossBudgetAccessService.personalOwner(to,actor);
            if (!personalTarget && !availableInGroup(groupId,to))
                fail(HttpStatus.FORBIDDEN,"Destination account is unavailable");
            access.write(groupId,to,entry.getCreatedBy(),actor,false);
            if (personalTarget && !availableInGroup(source,from) && !availableInGroup(groupId,to))
                fail(HttpStatus.FORBIDDEN,"Move has no group side");
            JsonNode before=source.equals(groupId) ? groupState(groupId,entry,actor)
                : json.valueToTree(Map.of("syncId",syncId,"scope","PERSONAL_ACCOUNT"));
            if(request.expectedVersion()==null || request.expectedVersion()<0) fail(HttpStatus.BAD_REQUEST,"Expected version is required");
            if(!request.expectedVersion().equals(entry.getVersion())) throw new GroupVersionConflictException(before);
            if(from.getAccount_id().equals(to.getAccount_id())) fail(HttpStatus.BAD_REQUEST,"Choose a different target account");
            MoveEdit edit = request.edit();
            boolean strictMove = !personalTarget;
            if (edit != null) {
                shared.validate(new fi.haagahelia.accounting.api.dto.SharedEntryDtos.Write(null,
                    request.expectedVersion(), edit.title(), entry.getType(), edit.amount(), edit.dateTime(),
                    edit.description(), request.categoryId(), request.defaultKey()), to, false);
                int offset = edit.offsetMinutes() == null ? 0 : edit.offsetMinutes();
                if (offset < -18 * 60 || offset > 18 * 60) fail(HttpStatus.BAD_REQUEST, "Invalid transaction time zone offset");
                if (!personalTarget && !acceptsDate(groupId, to, edit.dateTime().toInstant(ZoneOffset.ofTotalSeconds(offset * 60))))
                    fail(HttpStatus.CONFLICT, "The transaction date is outside the account access periods");
            } else if (strictMove && !acceptsDate(groupId, to, entry.getDateTime().toInstant(ZoneOffset.UTC))) {
                fail(HttpStatus.CONFLICT, "The transaction date is outside the account access periods");
            }
            if (edit == null && entry.getAmount().stripTrailingZeros().scale() > AmountPrecision.fractionDigits(to))
                fail(HttpStatus.BAD_REQUEST, AmountPrecision.validationMessage(AmountPrecision.fractionDigits(to)));
            Category selected=targetCategory(group,to,request,entry.getType(),actor);
            String previous=jdbc.queryForObject("SELECT current_setting('app.personal_actor',TRUE)",String.class);
            jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,actor.getId().toString());
            try {
                adjust(from,signed(entry).negate());
                if (edit != null) {
                    entry.setAmount(edit.amount());
                    entry.setDateTime(edit.dateTime());
                    entry.setTitle(edit.title().strip());
                    entry.setDescription(edit.description());
                }
                adjust(to,signed(entry));
                entry.moveToBudget(to,selected); entry.setLastEditedBy(actor); entries.flush();
                if (strictMove) {
                    Long targetShare = shareId(groupId, to);
                    if (targetShare != null) jdbc.queryForObject(
                        "SELECT disclose_moved_personal_entry(?, ?)", Object.class, targetShare, syncId);
                }
                JsonNode after=groupState(groupId,entry,actor);
                journal.saveAndFlush(new GroupAuditEvent(group,actor,"ENTRY_MOVE",entry.getId(),entry.getSyncId(),
                    CrossBudgetAccessService.ownedGroup(from,groupId)?from.getAccount_id():null,null,
                    CrossBudgetAccessService.ownedGroup(to,groupId)?to.getAccount_id():null,null,
                    json.writeValueAsString(before),json.writeValueAsString(after)));
                jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,previous==null?"":previous);
                return new Moved(syncId,entry.getVersion(),to.getGroup()==null?"PERSONAL":"GROUP");
            } catch(RuntimeException failure) {
                try { jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,previous==null?"":previous); }
                catch(RuntimeException cleanup) { failure.addSuppressed(cleanup); } throw failure;
            }
        });
    }
}
