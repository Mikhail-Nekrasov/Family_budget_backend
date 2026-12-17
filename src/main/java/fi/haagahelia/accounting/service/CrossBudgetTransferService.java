package fi.haagahelia.accounting.service;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.DeleteWrite;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.DeletionPrevented;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class CrossBudgetTransferService {
    private final CrossBudgetAccessService access;
    private final TransferRepository transfers;
    private final UserRepository users;
    private final GroupAuditEventRepository journal;
    private final SyncCommandService commands;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final EntityManager em;
    public CrossBudgetTransferService(CrossBudgetAccessService access,TransferRepository transfers,
            UserRepository users,GroupAuditEventRepository journal,SyncCommandService commands,JdbcTemplate jdbc,JsonMapper json,EntityManager em) {
        this.access=access; this.transfers=transfers; this.users=users; this.journal=journal;
        this.commands=commands; this.jdbc=jdbc; this.json=json; this.em=em;
    }
    private static void fail(HttpStatus status,String message) { throw new ResponseStatusException(status,message); }
    private boolean open(Long groupId,Account a) {
        return jdbc.queryForObject("""
            SELECT count(*) FROM personal_share s WHERE s.group_id=? AND s.account_sync_id=? AND s.active
            AND EXISTS(SELECT 1 FROM group_membership m WHERE m.group_id=s.group_id AND m.user_id=s.owner_id)
            """,Long.class,groupId,a.getSyncId())>0;
    }
    private void context(Long groupId,Account from,Account to) {
        if(from.getAccount_id().equals(to.getAccount_id())) fail(HttpStatus.BAD_REQUEST,"Choose different accounts");
        if(from.getGroup()!=null && !CrossBudgetAccessService.ownedGroup(from,groupId)
                || to.getGroup()!=null && !CrossBudgetAccessService.ownedGroup(to,groupId)) fail(HttpStatus.FORBIDDEN,"Different group budget");
        if(from.getUser()==null && to.getUser()==null) fail(HttpStatus.BAD_REQUEST,"Use the group-owned transfer API");
        if(!CrossBudgetAccessService.ownedGroup(from,groupId) && !CrossBudgetAccessService.ownedGroup(to,groupId) && !open(groupId,from) && !open(groupId,to))
            fail(HttpStatus.FORBIDDEN,"The transfer has no currently available side in this group");
    }
    private static void amount(BigDecimal value,Account a,boolean positive) {
        if(value==null || positive && value.signum()<=0 || value.stripTrailingZeros().scale()>AmountPrecision.fractionDigits(a)
                || value.stripTrailingZeros().precision()-value.stripTrailingZeros().scale()>36) fail(HttpStatus.BAD_REQUEST,"Invalid monetary amount");
    }
    private void adjust(Account a,BigDecimal delta) { BigDecimal balance=a.getAmount().add(delta); amount(balance,a,false); a.setAmount(balance); }
    private void applyMoney(Transfer t,boolean reverse) {
        adjust(t.getFromAccount(),reverse?t.getAmount():t.getAmount().negate());
        adjust(t.getToAccount(),reverse?t.getTargetAmount().negate():t.getTargetAmount());
    }
    private record Loaded(Transfer transfer,boolean deleted) {}
    private Loaded load(Long groupId,UUID syncId) {
        Transfer live=transfers.findBySyncId(syncId).orElse(null);
        if(live!=null) {
            if(live.getGroup()!=null) fail(HttpStatus.NOT_FOUND,"Use the group-owned transfer API");
            return new Loaded(live,false);
        }
        var rows=jdbc.queryForList("SELECT snapshot::text FROM context_transfer_tombstone WHERE sync_id=? AND NOT restored",String.class,syncId);
        if(rows.isEmpty()) fail(HttpStatus.NOT_FOUND,"Transfer not found in this context");
        JsonNode data=json.readTree(rows.get(0));
        Account from=access.account(data.path("from_account_id").longValue()),to=access.account(data.path("to_account_id").longValue());
        Transfer t=new Transfer(from,to,data.path("amount").decimalValue(),data.path("description").isNull()?null:data.path("description").asString());
        t.setTargetAmount(data.path("target_amount").decimalValue()); t.setDateTime(LocalDateTime.parse(data.path("date_time").asString()));
        t.restoreCurrencies(data.path("source_currency_code").asString(),data.path("target_currency_code").asString());
        t.assignSyncId(syncId); t.setBridgeGroup(em.getReference(BudgetGroup.class,data.path("bridge_group_id").isNull()?groupId:data.path("bridge_group_id").longValue()));
        t.restoreCreation(data.path("created_by").isNull()?null:users.getReferenceById(data.path("created_by").longValue()),
            data.path("recorded_at").isNull()?null:OffsetDateTime.parse(data.path("recorded_at").asString()).toInstant());
        return new Loaded(t,true);
    }
    private long version(Loaded loaded,Long groupId) {
        return loaded.deleted()?jdbc.queryForObject("SELECT version FROM context_transfer_tombstone WHERE sync_id=?",Long.class,loaded.transfer().getSyncId()):loaded.transfer().getVersion();
    }
    private TransferView view(Long groupId,Loaded loaded) {
        Transfer t=loaded.transfer(); var legs=new ArrayList<Leg>(); JsonNode common=null; long revision=-1;
        for(Account a:List.of(t.getFromAccount(),t.getToAccount())) {
            if(CrossBudgetAccessService.ownedGroup(a,groupId)) {
                legs.add(new Leg(a.getAccount_id(),a.getSyncId(),a.getName(),a.getAccount_id().equals(t.getFromAccount().getAccount_id())?t.getSourceCurrencyCode():t.getTargetCurrencyCode(),
                    a.getAccount_id().equals(t.getFromAccount().getAccount_id())?t.getAmount():t.getTargetAmount(),true,loaded.deleted(),a.getAccount_id().equals(t.getFromAccount().getAccount_id())?Direction.OUTGOING:Direction.INCOMING));
            }
        }
        var retained=jdbc.queryForList("""
            SELECT d.data::text,d.deleted,d.last_event_id,s.original_account_id,s.account_sync_id,s.account_name,s.currency_code,s.active
            FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id
            WHERE s.group_id=? AND d.entity_type='TRANSFER' AND d.sync_id=? ORDER BY s.id
            """,groupId,t.getSyncId());
        for(var row:retained) {
            JsonNode data=json.readTree((String)row.get("data")); String accountId=row.get("account_sync_id").toString();
            boolean outgoing=accountId.equals(data.path("fromAccountSyncId").asString());
            legs.add(new Leg(((Number)row.get("original_account_id")).longValue(),UUID.fromString(accountId),(String)row.get("account_name"),data.path(outgoing?"sourceCurrencyCode":"targetCurrencyCode").asString(),
                data.path(outgoing?"amount":"targetAmount").decimalValue(),(Boolean)row.get("active"),(Boolean)row.get("deleted"),outgoing?Direction.OUTGOING:Direction.INCOMING));
            long current=((Number)row.get("last_event_id")).longValue(); if(current>revision) { revision=current; common=data; }
        }
        if (legs.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Transfer is not disclosed to this group");
        boolean groupSide=CrossBudgetAccessService.ownedGroup(t.getFromAccount(),groupId)||CrossBudgetAccessService.ownedGroup(t.getToAccount(),groupId);
        if (groupSide) {
            return new TransferView(t.getSyncId(), version(loaded, groupId),
                t.getCreatedBy() == null ? null : t.getCreatedBy().getId(),
                t.getRecordedAt(), t.getDateTime(), t.getDescription(), legs, loaded.deleted());
        }
        if (common == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Transfer is not disclosed to this group");
        return new TransferView(t.getSyncId(), version(loaded, groupId), number(common, "createdByUserId"),
            instant(common, "recordedAt"), LocalDateTime.parse(common.path("dateTime").asString()),
            common.path("description").isNull() ? null : common.path("description").asString(), legs,
            legs.stream().allMatch(leg -> java.util.Objects.requireNonNull(leg).deleted()));
    }
    private static Long number(JsonNode node,String key) { return node.path(key).isNull()||node.path(key).isMissingNode()?null:node.path(key).longValue(); }
    private static Instant instant(JsonNode node,String key) { return node.path(key).isNull()||node.path(key).isMissingNode()?null:Instant.parse(node.path(key).asString()); }
    @Transactional(readOnly=true)
    public TransferView get(Long groupId,UUID syncId,User actor) {
        access.group(groupId,actor,false); return readable(groupId,syncId);
    }
    private TransferView readable(Long groupId,UUID syncId) {
        try { return view(groupId,load(groupId,syncId)); }
        catch(ResponseStatusException unavailable) {
            if(unavailable.getStatusCode().value()!=404) throw unavailable;
            return retained(groupId,syncId);
        }
    }
    private TransferView retained(Long groupId,UUID syncId) {
        var rows=jdbc.queryForList("""
            SELECT d.data::text,d.deleted,d.last_event_id,s.original_account_id,s.account_sync_id,s.account_name,s.currency_code,s.active
            FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id
            WHERE s.group_id=? AND d.entity_type='TRANSFER' AND d.sync_id=? ORDER BY d.last_event_id DESC
            """,groupId,syncId);
        var legs=new ArrayList<Leg>(); JsonNode common=null; Long version=null;
        for(var row:rows) {
            JsonNode data=json.readTree((String)row.get("data")); String accountId=row.get("account_sync_id").toString();
            if(common==null) { common=data; version=data.path("version").longValue(); }
            boolean outgoing=accountId.equals(data.path("fromAccountSyncId").asString());
            legs.add(new Leg(((Number)row.get("original_account_id")).longValue(),UUID.fromString(accountId),(String)row.get("account_name"),data.path(outgoing?"sourceCurrencyCode":"targetCurrencyCode").asString(),
                data.path(outgoing?"amount":"targetAmount").decimalValue(),(Boolean)row.get("active"),(Boolean)row.get("deleted"),outgoing?Direction.OUTGOING:Direction.INCOMING));
        }
        var deleted=jdbc.queryForList("SELECT snapshot::text FROM context_transfer_tombstone WHERE sync_id=?",String.class,syncId);
        boolean groupSide=false;
        if(!deleted.isEmpty()) {
            JsonNode data=json.readTree(deleted.get(0));
            for(String side:List.of("from","to")) {
                if(data.path("_"+side+"_group_id").isIntegralNumber() && data.path("_"+side+"_group_id").longValue()==groupId) {
                    groupSide=true;
                    legs.add(new Leg(data.path(side+"_account_id").longValue(),UUID.fromString(data.path("_"+side+"_sync_id").asString()),
                        data.path("_"+side+"_name").asString(),data.path(side.equals("from")?"source_currency_code":"target_currency_code").asString(),
                        data.path(side.equals("from")?"amount":"target_amount").decimalValue(),false,true,side.equals("from")?Direction.OUTGOING:Direction.INCOMING));
                    common=json.createObjectNode().put("createdByUserId",data.path("created_by").isNull()?null:data.path("created_by").longValue())
                        .put("recordedAt",data.path("recorded_at").isNull()?null:data.path("recorded_at").asString()).put("dateTime",data.path("date_time").asString()).put("description",data.path("description").isNull()?null:data.path("description").asString());
                    version=data.path("version").longValue();
                }
            }
        }
        if (legs.isEmpty() || common == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Transfer is not disclosed to this group");
        return new TransferView(syncId,version,number(common,"createdByUserId"),instant(common,"recordedAt"),LocalDateTime.parse(common.path("dateTime").asString()),
            common.path("description").isNull()?null:common.path("description").asString(),legs,groupSide||legs.stream().allMatch(leg -> java.util.Objects.requireNonNull(leg).deleted()));
    }
    @Transactional(readOnly=true)
    public PageResponse<TransferView> list(Long groupId,User actor,boolean includeDeleted,int page,int size) {
        access.group(groupId,actor,false);
        if(page<0 || size<1 || size>100) fail(HttpStatus.BAD_REQUEST,"Invalid page or size");
        String query="""
            SELECT t.sync_id FROM transfer t WHERE t.bridge_group_id=? AND
              (? OR EXISTS(SELECT 1 FROM account a WHERE a.account_id IN (t.from_account_id,t.to_account_id) AND a.group_id=?))
            UNION SELECT d.sync_id FROM group_disclosed_operation d JOIN personal_share s ON s.id=d.share_id
              WHERE s.group_id=? AND d.entity_type='TRANSFER' AND (? OR NOT d.deleted)
            """;
        var args=new ArrayList<Object>(List.of(groupId,includeDeleted,groupId,groupId,includeDeleted));
        if(includeDeleted) { query+=" UNION SELECT sync_id FROM context_transfer_tombstone WHERE group_id=?"; args.add(groupId); }
        long total=jdbc.queryForObject("SELECT count(*) FROM ("+query+") available",Long.class,args.toArray());
        args.add(size); args.add((long)page*size);
        var ids=jdbc.queryForList("SELECT sync_id FROM ("+query+") available ORDER BY sync_id LIMIT ? OFFSET ?",UUID.class,args.toArray());
        var rows=ids.stream().map(id->readable(groupId,id)).toList();
        return new PageResponse<>(rows,page,size,total,(int)((total+size-1)/size));
    }

    private record Key(Long groupId,UUID syncId,Object request) {}
    private CompletedCommand execute(Long groupId,UUID syncId,UUID commandId,String operation,Object request,User actor,int status,Supplier<?> action) {
        return commands.execute(actor.getId(),commandId,"GROUP_CROSS_TRANSFER_"+operation,new Key(groupId,syncId,request),status,()->{
            String previous=jdbc.queryForObject("SELECT current_setting('app.personal_actor',TRUE)",String.class);
            jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,actor.getId().toString());
            try {
                Object result=action.get(); em.flush(); jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,previous==null?"":previous); return result;
            } catch(RuntimeException failure) {
                try { jdbc.queryForObject("SELECT set_config('app.personal_actor',?,true)",String.class,previous==null?"":previous); }
                catch(RuntimeException cleanup) { failure.addSuppressed(cleanup); } throw failure;
            }
        });
    }
    private boolean betweenUsers(Account from, Account to) {
        return from.getUser() != null && to.getUser() != null && !from.getUser().getId().equals(to.getUser().getId());
    }
    private void requireSender(Account from, User actor) {
        if (from.getUser() != null && !CrossBudgetAccessService.personalOwner(from, actor))
            fail(HttpStatus.FORBIDDEN, "Only the source account owner can send this transfer");
    }
    private void rights(Long groupId, Transfer t, User actor, boolean deleting) {
        if (betweenUsers(t.getFromAccount(), t.getToAccount()) && t.getBridgeGroup() != null) {
            if (!Objects.equals(groupId, t.getBridgeGroup().getId()))
                fail(HttpStatus.FORBIDDEN, "Transfer belongs to another group");
            boolean sender = CrossBudgetAccessService.personalOwner(t.getFromAccount(), actor);
            boolean receiver = CrossBudgetAccessService.personalOwner(t.getToAccount(), actor);
            if (deleting ? sender || receiver : sender && t.getCreatedBy() != null && actor.getId().equals(t.getCreatedBy().getId())) return;
            fail(HttpStatus.FORBIDDEN, "Transfer is restricted to its sender and receiver");
        }
        context(groupId,t.getFromAccount(),t.getToAccount());
        access.write(groupId,t.getFromAccount(),t.getCreatedBy(),actor,false); access.write(groupId,t.getToAccount(),t.getCreatedBy(),actor,false);
    }
    private void expected(Long requested,long actual,Object state) {
        if(requested==null || requested<0) fail(HttpStatus.BAD_REQUEST,"Expected version is required");
        if(requested!=actual) throw new GroupVersionConflictException(state);
    }
    private void audit(BudgetGroup group,User actor,String action,Transfer t,TransferView before,TransferView after) {
        journal.saveAndFlush(new GroupAuditEvent(group,actor,action,t.getId(),t.getSyncId(),
            CrossBudgetAccessService.ownedGroup(t.getFromAccount(),group.getId())?t.getFromAccount().getAccount_id():null,
            CrossBudgetAccessService.ownedGroup(t.getToAccount(),group.getId())?t.getToAccount().getAccount_id():null,null,null,
            before==null?null:json.writeValueAsString(before),after==null?null:json.writeValueAsString(after)));
    }
    private static void fields(TransferWrite request) {
        if(request.dateTime()==null || request.description()!=null && request.description().length()>255) fail(HttpStatus.BAD_REQUEST,"Invalid transfer fields");
    }
    @Transactional
    public CompletedCommand create(Long groupId,UUID commandId,TransferWrite request,User actor) {
        BudgetGroup group=access.group(groupId,actor,true); Account from=access.account(request.fromAccountId()),to=access.account(request.toAccountId());
        context(groupId,from,to); requireSender(from,actor); access.write(groupId,from,null,actor,true); access.write(groupId,to,null,actor,true);
        return execute(groupId,request.syncId(),commandId,"CREATE",request,actor,201,()->{
            if(request.syncId()==null || request.expectedVersion()!=null) fail(HttpStatus.BAD_REQUEST,"New sync ID and no expected version are required");
            if(transfers.existsBySyncId(request.syncId()) || jdbc.queryForObject("SELECT count(*) FROM context_transfer_tombstone WHERE sync_id=?",Long.class,request.syncId())>0) fail(HttpStatus.CONFLICT,"Transfer sync ID is already in use");
            fields(request); BigDecimal target=request.targetAmount();
            if(from.getCurrencyCode().equals(to.getCurrencyCode()) && target==null) target=request.amount();
            amount(request.amount(),from,true); amount(target,to,true);
            if(from.getCurrencyCode().equals(to.getCurrencyCode()) && request.amount().compareTo(target)!=0) fail(HttpStatus.BAD_REQUEST,"Same-currency amounts must match");
            Transfer t=new Transfer(from,to,request.amount(),request.description()); t.setTargetAmount(target); t.setDateTime(request.dateTime());
            t.assignSyncId(request.syncId()); t.setBridgeGroup(group); t.recordCreation(actor); applyMoney(t,false); transfers.saveAndFlush(t);
            TransferView after=view(groupId,new Loaded(t,false)); audit(group,actor,"CROSS_TRANSFER_CREATE",t,null,after); return after;
        });
    }
    @Transactional
    public CompletedCommand update(Long groupId,UUID syncId,UUID commandId,TransferWrite request,User actor) {
        BudgetGroup group=access.group(groupId,actor,true); Loaded loaded=load(groupId,syncId); Transfer t=loaded.transfer(); rights(groupId,t,actor,false); TransferView before=view(groupId,loaded);
        return execute(groupId,syncId,commandId,"UPDATE",request,actor,200,()->{
            expected(request.expectedVersion(),version(loaded,groupId),before); fields(request);
            if(request.syncId()!=null && !syncId.equals(request.syncId())) fail(HttpStatus.BAD_REQUEST,"Sync ID cannot be changed");
            Account from=access.account(request.fromAccountId()),to=access.account(request.toAccountId()); context(groupId,from,to); requireSender(from,actor);
            access.write(groupId,from,t.getCreatedBy(),actor,false); access.write(groupId,to,t.getCreatedBy(),actor,false);
            if(loaded.deleted() && (from.getAccount_id().equals(t.getFromAccount().getAccount_id()) && !from.getCurrencyCode().equals(t.getSourceCurrencyCode())
                || to.getAccount_id().equals(t.getToAccount().getAccount_id()) && !to.getCurrencyCode().equals(t.getTargetCurrencyCode())))
                fail(HttpStatus.CONFLICT,"Original account currency changed; choose a compatible account");
            if(!loaded.deleted() && t.getBridgeGroup()==null) {
                jdbc.queryForObject("SELECT set_config('app.cross_group',?,true)",String.class,groupId.toString());
                jdbc.update("UPDATE transfer SET bridge_group_id=? WHERE sync_id=?",groupId,syncId); em.refresh(t);
                jdbc.queryForObject("SELECT set_config('app.cross_group','',true)",String.class);
            }
            if(!loaded.deleted()) applyMoney(t,true);
            BigDecimal source=request.amount()==null?t.getAmount():request.amount(),target=request.targetAmount()==null?t.getTargetAmount():request.targetAmount();
            for(Leg leg:before.legs()) {
                if(leg.accountId().equals(t.getFromAccount().getAccount_id()) && request.amount()!=null && request.amount().compareTo(leg.amount())==0) source=t.getAmount();
                if(leg.accountId().equals(t.getToAccount().getAccount_id()) && request.targetAmount()!=null && request.targetAmount().compareTo(leg.amount())==0) target=t.getTargetAmount();
            }
            if(from.getCurrencyCode().equals(to.getCurrencyCode()) && request.amount()!=null && request.targetAmount()==null) target=source;
            amount(source,from,true); amount(target,to,true);
            if(from.getCurrencyCode().equals(to.getCurrencyCode()) && source.compareTo(target)!=0) fail(HttpStatus.BAD_REQUEST,"Same-currency amounts must match");
            t.setFromAccount(from); t.setToAccount(to); t.setAmount(source); t.setTargetAmount(target);
            if(!Objects.equals(request.description(),before.description())) t.setDescription(request.description());
            if(!request.dateTime().equals(before.dateTime())) t.setDateTime(request.dateTime());
            applyMoney(t,false); if(loaded.deleted()) transfers.saveAndFlush(t); else transfers.flush();
            if(loaded.deleted()) {
                jdbc.update("UPDATE transfer SET version=? WHERE sync_id=?",request.expectedVersion()+1,syncId); em.refresh(t);
                jdbc.update("UPDATE context_transfer_tombstone SET restored=TRUE WHERE sync_id=?",syncId);
            }
            TransferView after=view(groupId,new Loaded(t,false)); audit(group,actor,loaded.deleted()?"CROSS_TRANSFER_RESTORE":"CROSS_TRANSFER_UPDATE",t,before,after); return after;
        });
    }
    @Transactional
    public CompletedCommand delete(Long groupId,UUID syncId,UUID commandId,DeleteWrite request,User actor) {
        BudgetGroup group=access.group(groupId,actor,true); Loaded loaded=load(groupId,syncId); Transfer t=loaded.transfer(); rights(groupId,t,actor,true); TransferView before=view(groupId,loaded);
        return execute(groupId,syncId,commandId,"DELETE",request,actor,200,()->{
            long actual=version(loaded,groupId);
            if(request.expectedVersion()!=null && request.expectedVersion()>=0 && request.expectedVersion()<actual) return new DeletionPrevented(t.getId(),actual,false,"CHANGED_SINCE_DELETE_BASE",before);
            expected(request.expectedVersion(),actual,before); if(loaded.deleted()) return before;
            if(t.getBridgeGroup()==null) {
                jdbc.queryForObject("SELECT set_config('app.cross_group',?,true)",String.class,groupId.toString());
                jdbc.update("UPDATE transfer SET bridge_group_id=? WHERE sync_id=?",groupId,syncId); em.refresh(t);
                jdbc.queryForObject("SELECT set_config('app.cross_group','',true)",String.class);
            }
            applyMoney(t,true); transfers.delete(t); transfers.flush(); TransferView after=view(groupId,load(groupId,syncId));
            audit(group,actor,"CROSS_TRANSFER_DELETE",t,before,after); return after;
        });
    }
}
