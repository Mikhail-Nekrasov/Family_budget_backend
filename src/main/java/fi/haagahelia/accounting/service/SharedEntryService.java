package fi.haagahelia.accounting.service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import jakarta.persistence.EntityManager;
import fi.haagahelia.accounting.api.dto.SharedEntryDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Operation;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class SharedEntryService {
    private final GroupSubscriptionPolicy subscription;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final AccountRepository accounts;
    private final CategoryRepository categories;
    private final EntryRepository entries;
    private final GroupOperationPermissionService permissions;
    private final PersonalShareService shares;
    private final SyncCommandService commands;
    private final SyncTombstoneRepository tombstones;
    private final SyncDependencyRecoveryService recovery;
    private final GroupAuditEventRepository journal;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final EntityManager em;
    public SharedEntryService(BudgetGroupRepository groups, GroupMembershipRepository members, AccountRepository accounts,
            CategoryRepository categories, EntryRepository entries, GroupOperationPermissionService permissions,
            PersonalShareService shares, SyncCommandService commands, SyncTombstoneRepository tombstones,
            SyncDependencyRecoveryService recovery, GroupAuditEventRepository journal, JdbcTemplate jdbc, JsonMapper json, EntityManager em, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.groups=groups; this.members=members; this.accounts=accounts; this.categories=categories; this.entries=entries;
        this.permissions=permissions; this.shares=shares; this.commands=commands; this.tombstones=tombstones;
        this.recovery=recovery; this.journal=journal; this.jdbc=jdbc; this.json=json; this.em=em;
    }
    private static void fail(HttpStatus status,String message) { throw new ResponseStatusException(status,message); }
    private record Scope(BudgetGroup group, Account account) {}
    private Scope scope(Long groupId,Long shareId,User actor,boolean lock) {
        var group=(lock?groups.findByIdForUpdate(groupId):groups.findById(groupId))
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Group not found"));
        if(!members.existsByGroup_IdAndUser(groupId,actor)) fail(HttpStatus.FORBIDDEN,"Group access denied");
        if (lock) subscription.requireWritable(group);
        var ids=jdbc.queryForList("SELECT source_account_id FROM personal_share WHERE id=? AND group_id=? AND active",Long.class,shareId,groupId);
        if(ids.isEmpty() || ids.get(0)==null) fail(HttpStatus.FORBIDDEN,"Personal account access is closed");
        Account account=accounts.findById(ids.get(0)).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Account not found"));
        if(account.getUser()==null || !members.existsByGroup_IdAndUser(groupId,account.getUser())) fail(HttpStatus.FORBIDDEN,"Personal account access is closed");
        return new Scope(group,account);
    }
    private boolean disclosedCategory(Long shareId,Category category) {
        return jdbc.queryForObject("""
            SELECT count(*) FROM group_disclosed_operation WHERE share_id=? AND entity_type='ENTRY'
            AND data->>'categorySyncId'=? AND data->>'categoryDefaultKey' IS NULL
            """,Long.class,shareId,category.getSyncId().toString())>0;
    }
    @Transactional(readOnly=true)
    public List<CategoryChoice> categories(Long groupId,Long shareId,User actor) {
        Scope scope=scope(groupId,shareId,actor,false); User owner=scope.account().getUser();
        var result=new ArrayList<CategoryChoice>();
        var preferences = jdbc.queryForList("SELECT CAST(settings AS text) FROM budget_preferences WHERE user_id=?",
            String.class, owner.getId());
        JsonNode appearance = preferences.isEmpty() ? json.createObjectNode() : json.readTree(preferences.get(0));
        var ownerCategories = categories.findByUser(owner);
        for (Category category : categories.findGroupCategories(groupId)) {
            String key = category.getDefaultKey();
            if (key == null) continue;
            Category source = ownerCategories.stream()
                .filter(item -> key.equals(item.getDefaultKey()) && item.getType() == category.getType())
                .findFirst().orElse(null);
            String icon = category.getGroupIconKey() != null ? category.getGroupIconKey()
                : categoryAppearance(appearance, source, "icon");
            String color = category.getGroupColor() != null ? category.getGroupColor()
                : categoryAppearance(appearance, source, "color");
            result.add(new CategoryChoice(null, null, key, category.getName(), category.getType(), null, icon, color));
        }
        for (Category category : ownerCategories) {
            if (category.getDefaultKey() == null && (owner.getId().equals(actor.getId()) || disclosedCategory(shareId, category))) {
                result.add(new CategoryChoice(category.getCategory_id(), category.getSyncId(), null,
                    category.getName(), category.getType(), owner.getUsername(),
                    categoryAppearance(appearance, category, "icon"), categoryAppearance(appearance, category, "color")));
            }
        }
        return result;
    }
    private static String categoryAppearance(JsonNode preferences, Category category, String field) {
        return category == null ? null : preferences.path("category:" + category.getSyncId() + ":" + field).asString(null);
    }

    private Category category(Scope scope,Long shareId,Long id,String key,EntryType type,User actor) {
        if((id==null)==(key==null)) fail(HttpStatus.BAD_REQUEST,"Choose one personal category or one default key");
        if(key!=null) {
            Category template=categories.findGroupCategories(scope.group().getId()).stream()
                .filter(c->key.equals(c.getDefaultKey()) && type==c.getType()).findFirst()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown default category"));
            return categories.findByUser(scope.account().getUser()).stream().filter(c->key.equals(c.getDefaultKey()) && type==c.getType()).findFirst()
                .orElseGet(()->categories.saveAndFlush(Category.fromTemplate(template.getName(),type,scope.account().getUser(),key)));
        }
        Category category=categories.findById(id).orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"Category access denied"));
        if(category.getUser()==null || !category.getUser().getId().equals(scope.account().getUser().getId()) || category.getType()!=type
                || (!actor.getId().equals(scope.account().getUser().getId()) && category.getDefaultKey()==null && !disclosedCategory(shareId,category))) {
            fail(HttpStatus.FORBIDDEN,"Category access denied");
        }
        return category;
    }
    Category targetCategory(BudgetGroup group, Account account, Long shareId, Long id, String key, EntryType type, User actor) {
        return category(new Scope(group,account),shareId,id,key,type,actor);
    }

    void validate(Write request,Account account,boolean create) {
        if(create && (request.syncId()==null || request.expectedVersion()!=null)) fail(HttpStatus.BAD_REQUEST,"New sync ID and no expected version are required");
        if(request.title()==null || request.title().isBlank() || request.title().length()>255
                || request.description()!=null && request.description().length()>255 || request.type()==null || request.dateTime()==null) fail(HttpStatus.BAD_REQUEST,"Invalid entry fields");
        BigDecimal value=request.amount();
        if(value==null || value.signum()<=0 || value.stripTrailingZeros().scale()>AmountPrecision.fractionDigits(account)
                || value.stripTrailingZeros().precision()-value.stripTrailingZeros().scale()>36) fail(HttpStatus.BAD_REQUEST,"Invalid amount");
    }
    private void adjust(Account account,BigDecimal delta) {
        BigDecimal balance=account.getAmount().add(delta);
        if(balance.stripTrailingZeros().precision()-balance.stripTrailingZeros().scale()>36) fail(HttpStatus.BAD_REQUEST,"Balance exceeds supported range");
        account.setAmount(balance);
    }
    private static BigDecimal signed(EntryType type,BigDecimal amount) { return type==EntryType.INCOME?amount:amount.negate(); }
    private record Key(Long groupId,Long shareId,UUID syncId,Object request) {}
    private CompletedCommand execute(Long groupId,Long shareId,UUID syncId,UUID commandId,String operation,Object request,User actor,int status,Supplier<?> action) {
        return commands.execute(actor.getId(),commandId,"GROUP_SHARED_ENTRY_"+operation,new Key(groupId,shareId,syncId,request),status,()-> {
            String previous=jdbc.queryForObject("SELECT current_setting('app.personal_actor',true)",String.class);
            jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,actor.getId().toString());
            try {
                Object response=action.get(); em.flush();
                jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,previous==null?"":previous);
                return response;
            } catch(RuntimeException failure) {
                try { jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,previous==null?"":previous); }
                catch(RuntimeException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        });
    }
    private void audit(Scope scope,User actor,String action,Entry entry,Operation before,Operation after) {
        journal.saveAndFlush(new GroupAuditEvent(scope.group(),actor,action,entry.getId(),entry.getSyncId(),scope.account().getAccount_id(),null,null,null,
            before==null?null:json.writeValueAsString(before),after==null?null:json.writeValueAsString(after)));
    }
    @Transactional
    public CompletedCommand create(Long groupId,Long shareId,UUID commandId,Write request,User actor) {
        Scope scope=scope(groupId,shareId,actor,true); permissions.requireCreate(groupId,scope.account().getAccount_id(),actor);
        return execute(groupId,shareId,request.syncId(),commandId,"CREATE",request,actor,201,()-> {
            validate(request,scope.account(),true);
            if(entries.existsBySyncId(request.syncId()) || jdbc.queryForObject("SELECT count(*) FROM personal_event_origin WHERE entity_type='ENTRY' AND sync_id=?",Long.class,request.syncId())>0)
                fail(HttpStatus.CONFLICT,"Entry sync ID is already in use");
            Category category=category(scope,shareId,request.categoryId(),request.defaultKey(),request.type(),actor);
            Entry entry=new Entry(request.title().strip(),request.type(),request.amount(),request.dateTime(),request.description(),category,scope.account(),scope.account().getUser());
            entry.assignSyncId(request.syncId()); entry.recordCreation(actor); entry.setLastEditedBy(actor);
            int offset = request.offsetMinutes() == null ? 0 : request.offsetMinutes();
            if (offset < -18 * 60 || offset > 18 * 60) fail(HttpStatus.BAD_REQUEST, "Invalid transaction time zone offset");
            var instant = request.dateTime().atOffset(ZoneOffset.ofTotalSeconds(offset * 60));
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT personal_share_covers_instant(?, ?)",
                    Boolean.class, shareId, instant))) {
                fail(HttpStatus.CONFLICT, "The transaction date is outside the account access periods");
            }
            String previous = jdbc.queryForObject("SELECT current_setting('app.operation_instant', TRUE)", String.class);
            jdbc.queryForObject("SELECT set_config('app.operation_instant', ?, true)", String.class, instant.toString());
            adjust(scope.account(),signed(entry.getType(),entry.getAmount())); entries.saveAndFlush(entry);
            jdbc.queryForObject("SELECT set_config('app.operation_instant', ?, true)", String.class, previous == null ? "" : previous);
            Operation after=shares.entryProjection(groupId,shareId,entry.getSyncId(),actor); audit(scope,actor,"SHARED_ENTRY_CREATE",entry,null,after);
            return after;
        });
    }
    private Operation editable(Long groupId,Long shareId,UUID syncId,Scope scope,User actor) {
        Operation before=shares.entryProjection(groupId,shareId,syncId,actor);
        JsonNode author=before.data().get("createdByUserId");
        User creator=author==null || author.isNull()?null:em.getReference(User.class,author.longValue());
        permissions.requireAccountChange(groupId,scope.account().getAccount_id(),creator,actor);
        return before;
    }
    private void version(Long requested,Operation current) {
        if(requested==null || requested<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A non-negative expected version is required");
        if(!requested.equals(current.sourceVersion())) throw new GroupVersionConflictException(current,current.deleted());
    }
    private Entry existing(UUID syncId,Scope scope) {
        Entry entry=entries.findOwnedBySyncId(syncId,scope.account().getUser()).orElse(null);
        if(entry!=null && !entry.getAccount().getAccount_id().equals(scope.account().getAccount_id())) fail(HttpStatus.CONFLICT,"Entry is no longer on this shared account");
        return entry;
    }
    private Entry restore(UUID syncId,Long expected,Scope scope) {
        var rows=jdbc.queryForList("SELECT restore_snapshot::text FROM sync_tombstone WHERE user_id=? AND entity_type='ENTRY' AND sync_id=? AND NOT restored FOR UPDATE",
            String.class,scope.account().getUser().getId(),syncId);
        if(rows.isEmpty() || rows.get(0)==null) fail(HttpStatus.GONE,"Entry cannot be restored from its stored deletion");
        JsonNode state=json.readTree(rows.get(0));
        if(!state.path("shared_entry_complete").asBoolean() || state.path("account_id").longValue()!=scope.account().getAccount_id()) fail(HttpStatus.GONE,"A complete source snapshot is required for restoration");
        recovery.nextRestoreVersion(scope.account().getUser().getId(),"ENTRY",syncId,expected,EntryType.valueOf(state.path("type").asString()));
        Category category=categories.findById(state.path("category_id").longValue()).orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT,"Original category is unavailable"));
        Entry entry=new Entry(state.path("title").asString(),EntryType.valueOf(state.path("type").asString()),state.path("amount").decimalValue(),
            LocalDateTime.parse(state.path("date_time").asString()),state.path("description").isNull()?null:state.path("description").asString(),category,scope.account(),scope.account().getUser());
        entry.assignSyncId(syncId); return entry;
    }
    private void apply(Entry entry,Write request,Operation base,Scope scope,Long shareId,User actor) {
        JsonNode data=base.data();
        if(!request.title().strip().equals(data.path("title").asString())) entry.setTitle(request.title().strip());
        if(request.type()!=EntryType.valueOf(data.path("type").asString())) entry.setType(request.type());
        if(request.amount().compareTo(data.path("amount").decimalValue())!=0) entry.setAmount(request.amount());
        if(!request.dateTime().equals(LocalDateTime.parse(data.path("dateTime").asString()))) entry.setDateTime(request.dateTime());
        if(!Objects.equals(request.description(),data.path("description").isNull()?null:data.path("description").asString())) entry.setDescription(request.description());
        boolean changedCategory=request.defaultKey()!=null && !request.defaultKey().equals(data.path("categoryDefaultKey").asString())
            || request.categoryId()!=null && (data.path("categoryDefaultKey").isNull() || data.path("categoryDefaultKey").isMissingNode())
                && !Objects.equals(request.categoryId(),data.path("categoryId").longValue());
        if(request.categoryId()!=null && request.defaultKey()!=null) fail(HttpStatus.BAD_REQUEST,"Choose only one category representation");
        if(changedCategory || request.categoryId()!=null && request.defaultKey()==null && !data.path("categoryDefaultKey").isNull() && !data.path("categoryDefaultKey").isMissingNode())
            entry.setCategory(category(scope,shareId,request.categoryId(),request.defaultKey(),entry.getType(),actor));
        if(entry.getCategory().getType()!=entry.getType()) fail(HttpStatus.BAD_REQUEST,"Select a category matching the entry type");
        entry.setLastEditedBy(actor);
    }
    @Transactional
    public CompletedCommand update(Long groupId,Long shareId,UUID syncId,UUID commandId,Write request,User actor) {
        Scope scope=scope(groupId,shareId,actor,true); Operation before=editable(groupId,shareId,syncId,scope,actor);
        return execute(groupId,shareId,syncId,commandId,"UPDATE",request,actor,200,()-> {
            validate(request,scope.account(),false); version(request.expectedVersion(),before);
            if(request.syncId()!=null && !syncId.equals(request.syncId())) fail(HttpStatus.BAD_REQUEST,"Sync ID cannot be changed");
            Entry entry=existing(syncId,scope); boolean restored=entry==null;
            if(entry == null) entry=restore(syncId,request.expectedVersion(),scope);
            else adjust(scope.account(),signed(entry.getType(),entry.getAmount()).negate());
            apply(entry,request,before,scope,shareId,actor); adjust(scope.account(),signed(entry.getType(),entry.getAmount()));
            if(restored) entries.saveAndFlush(entry); else entries.flush();
            if(restored) recovery.finishFinancialRestore(scope.account().getUser().getId(),"ENTRY",syncId,request.expectedVersion()+1,entry);
            Operation after=shares.entryProjection(groupId,shareId,syncId,actor); audit(scope,actor,restored?"SHARED_ENTRY_RESTORE":"SHARED_ENTRY_UPDATE",entry,before,after);
            return after;
        });
    }
    @Transactional
    public CompletedCommand delete(Long groupId,Long shareId,UUID syncId,UUID commandId,DeleteWrite request,User actor) {
        Scope scope=scope(groupId,shareId,actor,true); Operation before=editable(groupId,shareId,syncId,scope,actor);
        return execute(groupId,shareId,syncId,commandId,"DELETE",request,actor,200,()-> {
            if(request.expectedVersion()==null || request.expectedVersion()<0) fail(HttpStatus.BAD_REQUEST,"Expected version is required");
            Entry entry=existing(syncId,scope);
            if(entry==null) { version(request.expectedVersion(),before); return new Deleted(null,request.expectedVersion(),true); }
            if(request.expectedVersion()<entry.getVersion()) return new DeletionPrevented(entry.getId(),before.sourceVersion(),false,"CHANGED_SINCE_DELETE_BASE",before);
            version(request.expectedVersion(),before);
            tombstones.recordEntryDeletion(scope.account().getUser().getId(),syncId);
            adjust(scope.account(),signed(entry.getType(),entry.getAmount()).negate()); entries.delete(entry); entries.flush();
            audit(scope,actor,"SHARED_ENTRY_DELETE",entry,before,shares.entryProjection(groupId,shareId,syncId,actor));
            return new Deleted(entry.getId(),request.expectedVersion(),true);
        });
    }
}
