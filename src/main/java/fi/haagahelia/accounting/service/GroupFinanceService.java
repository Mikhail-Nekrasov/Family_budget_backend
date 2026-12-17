package fi.haagahelia.accounting.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.data.domain.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.json.JsonMapper;

@Service
public class GroupFinanceService {
    private final GroupSubscriptionPolicy subscription;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final AccountRepository accounts;
    private final CategoryRepository categories;
    private final EntryRepository entries;
    private final TransferRepository transfers;
    private final GroupAuditEventRepository journal;
    private final GroupOperationPermissionService permissions;
    private final SyncCommandService commands;
    private final TransferService transferService;
    private final JsonMapper json;
    private final GroupDeletionRecoveryService recovery;
    private final GroupMetadataService metadata;

    public GroupFinanceService(BudgetGroupRepository groups, GroupMembershipRepository members,
            AccountRepository accounts, CategoryRepository categories, EntryRepository entries,
            TransferRepository transfers, GroupAuditEventRepository journal,
            GroupOperationPermissionService permissions, SyncCommandService commands,
            TransferService transferService, JsonMapper json, GroupDeletionRecoveryService recovery, GroupMetadataService metadata, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.groups = groups; this.members = members; this.accounts = accounts; this.categories = categories;
        this.entries = entries; this.transfers = transfers; this.journal = journal;
        this.permissions = permissions; this.commands = commands; this.transferService = transferService; this.json = json; this.recovery = recovery; this.metadata = metadata;
    }

    private static void fail(HttpStatus status, String message) { throw new ResponseStatusException(status, message); }
    private BudgetGroup group(Long id, User actor, boolean lock) {
        BudgetGroup group = (lock ? groups.findByIdForUpdate(id) : groups.findById(id))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));
        if (!members.existsByGroup_IdAndUser(id, actor)) fail(HttpStatus.FORBIDDEN, "Group access denied");
        if (lock) subscription.requireWritable(group);
        return group;
    }
    private void manager(BudgetGroup group, User actor) {
        if (!group.getOwner().getId().equals(actor.getId())
                && members.findByGroup_IdAndUser(group.getId(), actor).orElseThrow().getRole() != GroupMemberRole.ADMIN) {
            fail(HttpStatus.FORBIDDEN, "Group management access denied");
        }
    }
    private Account account(Long groupId, Long id, boolean active) {
        if (id == null) fail(HttpStatus.BAD_REQUEST, "Account is required");
        Account account = accounts.findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));
        if (account.getGroup() == null || !groupId.equals(account.getGroup().getId())) {
            fail(HttpStatus.FORBIDDEN, "A group-owned account in this group is required");
        }
        if (active && account.getArchivedAt() != null) fail(HttpStatus.CONFLICT, "The account is archived");
        return account;
    }
    private Category category(Long groupId, Long id, EntryType type) {
        if (id == null || type == null) fail(HttpStatus.BAD_REQUEST, "Category and entry type are required");
        Category category = categories.findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Category not found"));
        if (category.getGroup() == null || !groupId.equals(category.getGroup().getId())) fail(HttpStatus.FORBIDDEN, "Group category access denied");
        if (category.getType() != type) fail(HttpStatus.BAD_REQUEST, "Category type does not match entry type");
        return category;
    }
    private Entry entry(Long groupId, Long id) {
        Entry entry = entries.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Entry not found"));
        if (entry.getGroup() == null || !groupId.equals(entry.getGroup().getId())) fail(HttpStatus.FORBIDDEN, "Group entry access denied");
        return entry;
    }
    private Transfer transfer(Long groupId, Long id) {
        Transfer transfer = transfers.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transfer not found"));
        if (transfer.getGroup() == null || !groupId.equals(transfer.getGroup().getId())) fail(HttpStatus.FORBIDDEN, "Group transfer access denied");
        return transfer;
    }
    private static String text(String value, String field, boolean required) {
        if (required && (value == null || value.isBlank())) fail(HttpStatus.BAD_REQUEST, field + " is required");
        if (value != null && value.length() > 255) fail(HttpStatus.BAD_REQUEST, field + " must not exceed 255 characters");
        return value == null ? "" : value.strip();
    }
    private static void amount(BigDecimal value, Account account, boolean positive) {
        if (value == null || (positive && value.signum() <= 0)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid amount");
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.scale() > AmountPrecision.fractionDigits(account)
                || normalized.precision() - normalized.scale() > 36) fail(HttpStatus.BAD_REQUEST, "Amount exceeds the currency precision or supported range");
    }
    private static void version(Long expected, Long actual, Object state) {
        if (expected == null || expected < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected version is required");
        if (!expected.equals(actual)) throw new GroupVersionConflictException(state);
    }
    private static void newIdentity(UUID syncId, Long version) {
        if (syncId == null || version != null) fail(HttpStatus.BAD_REQUEST, "A new sync ID and no expected version are required");
    }
    private static void sameIdentity(UUID requested, UUID actual) {
        if (requested != null && !requested.equals(actual)) fail(HttpStatus.BAD_REQUEST, "Sync ID cannot be changed");
    }
    private void adjust(Account account, BigDecimal delta) {
        BigDecimal balance = account.getAmount().add(delta);
        amount(balance, account, false);
        account.setAmount(balance);
    }
    private static BigDecimal signed(EntryType type, BigDecimal amount) { return type == EntryType.INCOME ? amount : amount.negate(); }
    private record CommandRequest(Long groupId, Long targetId, Object request) {}

    private CompletedCommand execute(Long groupId, UUID commandId, String operation, Long target,
            Object request, User actor, int status, Supplier<?> action) {
        group(groupId, actor, true);
        if (commandId == null) fail(HttpStatus.BAD_REQUEST, "Command ID is required");
        return commands.execute(actor.getId(), commandId, "GROUP_" + operation,
            new CommandRequest(groupId, target == null ? 0L : target, request), status, action);
    }
    private void audit(BudgetGroup group, User actor, String action, Long id, UUID syncId,
            Long accountId, Long otherId, Object before, Object after) {
        journal.saveAndFlush(new GroupAuditEvent(group, actor, action, id, syncId, accountId, otherId,
            after instanceof TransferState t ? t.fromAccountId() : null,
            after instanceof TransferState t ? t.toAccountId() : null, before == null ? null : json.writeValueAsString(before), after == null ? null : json.writeValueAsString(after)));
    }
    private Mutation result(Object operation, Account... changedAccounts) {
        accounts.flush();
        return new Mutation(operation, Arrays.stream(changedAccounts).distinct().map(this::state).toList());
    }
    private AccountState state(Account a) { return GroupMetadataStates.account(a); }
    private EntryState state(Entry e) { return new EntryState(e.getId(), e.getSyncId(), e.getVersion(), e.getTitle(), e.getType(), e.getAmount(), e.getDateTime(), e.getDescription(), e.getAccount().getAccount_id(), e.getAccount().getName(), e.getAccount().getCurrencyCode(), e.getCategory().getCategory_id(), e.getCategory().getName(), e.getCreatedBy() == null ? null : e.getCreatedBy().getId(), e.getCreatedBy() == null ? null : e.getCreatedBy().getUsername(), e.getRecordedAt(), e.getLastEditedBy() == null ? null : e.getLastEditedBy().getId()); }
    private TransferState state(Transfer t) { return new TransferState(t.getId(), t.getSyncId(), t.getVersion(), t.getFromAccount().getAccount_id(), t.getFromAccount().getName(), t.getToAccount().getAccount_id(), t.getToAccount().getName(), t.getAmount(), t.getTargetAmount(), t.getSourceCurrencyCode(), t.getTargetCurrencyCode(), t.getDateTime(), t.getDescription(), t.getCreatedBy() == null ? null : t.getCreatedBy().getId(), t.getCreatedBy() == null ? null : t.getCreatedBy().getUsername(), t.getRecordedAt()); }
    private static Pageable page(int page, int size) {
        if (page < 0 || size < 1 || size > 100) fail(HttpStatus.BAD_REQUEST, "Invalid page or size");
        return PageRequest.of(page, size);
    }
    private static <T> PageResponse<T> page(Page<T> result) { return new PageResponse<>(result.getContent(), result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()); }

    @Transactional(readOnly = true)
    public List<AccountState> accounts(Long groupId, User actor) {
        group(groupId, actor, false);
        return accounts.findGroupAccounts(groupId).stream().map(this::state).toList();
    }
    @Transactional(readOnly = true)
    public List<CategoryState> categories(Long groupId, User actor) {
        group(groupId, actor, false);
        return categories.findGroupCategories(groupId).stream().map(GroupMetadataStates::category).toList();
    }
    @Transactional(readOnly = true)
    public PageResponse<EntryState> entries(Long groupId, User actor, int page, int size) {
        group(groupId, actor, false);
        return page(entries.findByGroup_IdOrderByDateTimeDescIdDesc(groupId, page(page, size)).map(this::state));
    }
    @Transactional(readOnly = true)
    public PageResponse<TransferState> transfers(Long groupId, User actor, int page, int size) {
        group(groupId, actor, false);
        return page(transfers.findByGroup_IdOrderByDateTimeDescIdDesc(groupId, page(page, size)).map(this::state));
    }
    @Transactional(readOnly = true)
    public PageResponse<AuditState> journal(Long groupId, User actor, int page, int size) {
        group(groupId, actor, false);
        return page(journal.findByGroup_IdAndFinancialOrderByIdDesc(groupId, true, page(page, size)).map(e -> new AuditState(e.getId(), e.getActor().getId(), e.getActorUsername(), e.getOccurredAt(), e.getAction(), e.getEntityId(), e.getBeforeState() == null ? null : json.readTree(e.getBeforeState()), e.getAfterState() == null ? null : json.readTree(e.getAfterState()))));
    }

    private void configure(Account account, AccountWrite request, boolean initial) {
        account.setName(text(request.name(), "Account name", true));
        account.setDescription(text(request.description(), "Description", false));
        String currency = request.currencyCode();
        if (currency == null || !currency.matches("[A-Z]{3}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A three-letter currency code is required");
        try {
            int digits = Currency.getInstance(currency).getDefaultFractionDigits();
            if (digits < 0 || digits > 2) fail(HttpStatus.BAD_REQUEST, "Unsupported currency precision");
        } catch (IllegalArgumentException ex) { fail(HttpStatus.BAD_REQUEST, "Unknown currency code"); }
        if (!initial && (journal.accountHasHistory(account.getGroup().getId(), account.getAccount_id())
                || entries.existsByAccount(account) || transfers.accountHasTransfers(account.getAccount_id()))) {
            if (!currency.equals(account.getCurrencyCode()) || request.openingBalance() != null) fail(HttpStatus.CONFLICT, "Currency and opening balance cannot change after financial activity");
        }
        account.setCurrencyCode(currency);
        if (request.openingBalance() != null) {
            account.setAmount(request.openingBalance());
            account.setOpeningBalance(request.openingBalance());
        }
        amount(account.getAmount(), account, false);
        if (request.iconKey() != null) {
            if (!request.iconKey().matches("[A-Za-z0-9_-]{1,64}")) fail(HttpStatus.BAD_REQUEST, "Invalid icon key");
            account.setIconKey(request.iconKey());
        }
    }
    @Transactional
    public CompletedCommand createAccount(Long groupId, UUID commandId, AccountWrite request, User actor) {
        return execute(groupId, commandId, "CREATE_ACCOUNT", null, request, actor, 201, () -> {
            BudgetGroup group = group(groupId, actor, true); manager(group, actor);
            newIdentity(request.syncId(), request.expectedVersion());
            if (accounts.existsBySyncId(request.syncId()) || recovery.identityWasDeleted("ACCOUNT", request.syncId())) fail(HttpStatus.CONFLICT, "Account sync ID is already in use");
            Account account = Account.forGroup("", BigDecimal.ZERO, "", group);
            account.assignSyncId(request.syncId()); configure(account, request, true);
            accounts.saveAndFlush(account);
            AccountState created = state(account);
            metadata.accountEvent(groupId, actor, "ACCOUNT_CREATE", null, created);
            return created;
        });
    }
    private record EditableAccount(Account entity, GroupDeletionRecoveryService.Deleted deleted) {}
    private EditableAccount editableAccount(Long groupId, Long id, Long expected, boolean active) {
        if (accounts.findById(id).isEmpty()) {
            var deleted = recovery.deletedMetadata(groupId, "ACCOUNT", id, expected, true);
            Account account = (Account) recovery.restoreMetadata(deleted);
            if (active && account.getArchivedAt() != null) fail(HttpStatus.CONFLICT, "The account is archived");
            return new EditableAccount(account, deleted);
        }
        Account account = account(groupId, id, active); version(expected, account.getVersion(), state(account));
        return new EditableAccount(account, null);
    }

    @Transactional
    public CompletedCommand updateAccount(Long groupId, Long id, UUID commandId, AccountWrite request, User actor) {
        return execute(groupId, commandId, "UPDATE_ACCOUNT", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true); manager(group, actor);
            EditableAccount loaded = editableAccount(groupId, id, request.expectedVersion(), true);
            Account account = loaded.entity(); AccountState before = state(account);
            sameIdentity(request.syncId(), account.getSyncId()); configure(account, request, false);
            accounts.flush(); AccountState after = state(account);
            if (loaded.deleted() == null) metadata.accountEvent(groupId, actor, "ACCOUNT_UPDATE", before, after);
            else metadata.restoredAccountEvent(groupId, actor, loaded.deleted().serverState(), after);
            return after;
        });
    }
    @Transactional
    public CompletedCommand archiveAccount(Long groupId, Long id, UUID commandId, ArchiveWrite request, User actor) {
        return execute(groupId, commandId, "ARCHIVE_ACCOUNT", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true); manager(group, actor);
            EditableAccount loaded = editableAccount(groupId, id, request.expectedVersion(), false);
            Account account = loaded.entity(); AccountState before = state(account);
            if (request.archived() == null) fail(HttpStatus.BAD_REQUEST, "Archived flag is required");
            account.setArchivedAt(request.archived() ? Instant.now() : null); accounts.flush(); AccountState after = state(account);
            if (loaded.deleted() == null) metadata.accountEvent(groupId, actor, "ACCOUNT_ARCHIVE", before, after);
            else metadata.restoredAccountEvent(groupId, actor, loaded.deleted().serverState(), after);
            return after;
        });
    }
    @Transactional
    public CompletedCommand deleteAccount(Long groupId, Long id, UUID commandId, DeleteWrite request, User actor) {
        return execute(groupId, commandId, "DELETE_ACCOUNT", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true); manager(group, actor);
            if (accounts.findById(id).isEmpty()) {
                var deleted = recovery.deletedMetadata(groupId, "ACCOUNT", id, request.expectedVersion(), false);
                return new Deleted(id, deleted.version(), true);
            }
            Account account = account(groupId, id, false);
            if (request.expectedVersion() != null && request.expectedVersion() >= 0 && request.expectedVersion() < account.getVersion()) {
                return new DeletionPrevented(id, account.getVersion(), false, "CHANGED_SINCE_DELETE_BASE", state(account));
            }
            version(request.expectedVersion(), account.getVersion(), state(account)); AccountState before = state(account);
            if (entries.existsByAccount(account) || transfers.accountHasTransfers(id)) fail(HttpStatus.CONFLICT, "Account still has operations");
            accounts.deleteOwnedGroupAccount(groupId, id);
            metadata.accountEvent(groupId, actor, "ACCOUNT_DELETE", before, null);
            return new Deleted(id, request.expectedVersion(), true);
        });
    }
    @Transactional
    public CompletedCommand adjustBalance(Long groupId, Long id, UUID commandId, BalanceWrite request, User actor) {
        return execute(groupId, commandId, "ADJUST_BALANCE", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true); manager(group, actor);
            EditableAccount loaded = editableAccount(groupId, id, request.expectedVersion(), true);
            Account account = loaded.entity();
            String reason = text(request.reason(), "Balance adjustment reason", true); amount(request.balance(), account, false);
            Object balanceBefore = new BalanceState(id, account.getAmount(), reason);
            account.setAmount(request.balance()); accounts.flush();
            if (loaded.deleted() != null) metadata.restoredAccountEvent(groupId, actor, loaded.deleted().serverState(), state(account));
            audit(group, actor, "BALANCE_ADJUST", id, account.getSyncId(), id, null, balanceBefore, new BalanceState(id, account.getAmount(), reason));
            return state(account);
        });
    }
    private void validateEntry(EntryWrite request, Account account) {
        text(request.title(), "Title", true); text(request.description(), "Description", false);
        if (request.dateTime() == null) fail(HttpStatus.BAD_REQUEST, "Operation date and time are required");
        amount(request.amount(), account, true);
    }
    @Transactional
    public CompletedCommand createEntry(Long groupId, UUID commandId, EntryWrite request, User actor) {
        return execute(groupId, commandId, "CREATE_ENTRY", null, request, actor, 201, () -> {
            BudgetGroup group = group(groupId, actor, true); newIdentity(request.syncId(), request.expectedVersion());
            recovery.prepareDependencies(groupId, Arrays.asList(request.accountId()), request.categoryId(), actor);
            Account account = account(groupId, request.accountId(), true);
            permissions.requireCreate(groupId, account.getAccount_id(), actor);
            Category category = category(groupId, request.categoryId(), request.type()); validateEntry(request, account);
            if (entries.existsBySyncId(request.syncId()) || journal.existsByEntitySyncId(request.syncId())) fail(HttpStatus.CONFLICT, "Entry sync ID is already in use");
            Entry entry = Entry.forGroup(request.title().strip(), request.type(), request.amount(), request.dateTime(), request.description(), category, account, group);
            entry.assignSyncId(request.syncId()); entry.recordCreation(actor); entry.setLastEditedBy(actor);
            adjust(account, signed(entry.getType(), entry.getAmount())); entries.saveAndFlush(entry);
            EntryState state = state(entry); audit(group, actor, "ENTRY_CREATE", entry.getId(), entry.getSyncId(), account.getAccount_id(), null, null, state);
            return result(state, account);
        });
    }
    @Transactional
    public CompletedCommand updateEntry(Long groupId, Long id, UUID commandId, EntryWrite request, User actor) {
        return execute(groupId, commandId, "UPDATE_ENTRY", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true);
            recovery.prepareDependencies(groupId, Arrays.asList(request.accountId()), request.categoryId(), actor);
            GroupDeletionRecoveryService.Deleted deleted = null;
            Entry entry;
            if (entries.findById(id).isEmpty()) {
                deleted = recovery.deletedOperation(groupId, "ENTRY", id, request.expectedVersion(), true);
                entry = recovery.restoreEntry(deleted, actor);
            } else entry = entry(groupId, id);
            permissions.requireEntryChange(groupId, id, actor);
            version(request.expectedVersion(), entry.getVersion(), state(entry)); sameIdentity(request.syncId(), entry.getSyncId());
            Account old = account(groupId, entry.getAccount().getAccount_id(), true);
            Account selected = account(groupId, request.accountId(), true);
            if (!old.getCurrencyCode().equals(selected.getCurrencyCode())) fail(HttpStatus.BAD_REQUEST, "An entry can only move between accounts of the same currency");
            if (!old.getAccount_id().equals(selected.getAccount_id())) {
                // Moving does not change authorship; permission is checked as an edit at both ends.
                permissions.requireAccountChange(groupId, selected.getAccount_id(), entry.getCreatedBy(), actor);
            }
            Category category = category(groupId, request.categoryId(), request.type()); validateEntry(request, selected);
            EntryState before = state(entry);
            if (deleted == null) adjust(old, signed(entry.getType(), entry.getAmount()).negate());
            adjust(selected, signed(request.type(), request.amount()));
            entry.setAccount(selected); entry.setCategory(category); entry.setTitle(request.title().strip()); entry.setType(request.type());
            entry.setAmount(request.amount()); entry.setDateTime(request.dateTime()); entry.setDescription(request.description()); entry.setLastEditedBy(actor);
            entries.flush();
            if (deleted != null) recovery.finish(deleted, entry, entry.getVersion());
            EntryState after = state(entry);
            audit(group, actor, deleted == null ? "ENTRY_UPDATE" : "ENTRY_RESTORE", id, entry.getSyncId(), old.getAccount_id(), selected.getAccount_id(), before, after);
            return result(after, old, selected);
        });
    }
    @Transactional
    public CompletedCommand deleteEntry(Long groupId, Long id, UUID commandId, DeleteWrite request, User actor) {
        return execute(groupId, commandId, "DELETE_ENTRY", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true);
            if (entries.findById(id).isEmpty()) {
                var deleted = recovery.deletedOperation(groupId, "ENTRY", id, request.expectedVersion(), false);
                return result(new Deleted(id, deleted.version(), true));
            }
            Entry entry = entry(groupId, id);
            permissions.requireEntryChange(groupId, id, actor);
            if (request.expectedVersion() != null && request.expectedVersion() >= 0 && request.expectedVersion() < entry.getVersion()) {
                return result(new DeletionPrevented(id, entry.getVersion(), false, "CHANGED_SINCE_DELETE_BASE", state(entry)), entry.getAccount());
            }
            version(request.expectedVersion(), entry.getVersion(), state(entry));
            Account account = account(groupId, entry.getAccount().getAccount_id(), true); EntryState before = state(entry);
            adjust(account, signed(entry.getType(), entry.getAmount()).negate()); entries.delete(entry); entries.flush();
            audit(group, actor, "ENTRY_DELETE", id, entry.getSyncId(), account.getAccount_id(), null, before, null);
            return result(new Deleted(id, request.expectedVersion(), true), account);
        });
    }
    private void validateTransfer(TransferWrite request, Account from, Account to) {
        if (from.getAccount_id().equals(to.getAccount_id())) fail(HttpStatus.BAD_REQUEST, "Transfer accounts must be different");
        text(request.description(), "Description", false);
        if (request.dateTime() == null) fail(HttpStatus.BAD_REQUEST, "Operation date and time are required");
        amount(request.amount(), from, true);
        BigDecimal target = request.targetAmount();
        if (target == null && from.getCurrencyCode().equals(to.getCurrencyCode())) target = request.amount();
        amount(target, to, true);
        if (from.getCurrencyCode().equals(to.getCurrencyCode()) && target != null && target.compareTo(request.amount()) != 0) fail(HttpStatus.BAD_REQUEST, "Same-currency transfer amounts must match");
    }
    @Transactional
    public CompletedCommand createTransfer(Long groupId, UUID commandId, TransferWrite request, User actor) {
        return execute(groupId, commandId, "CREATE_TRANSFER", null, request, actor, 201, () -> {
            BudgetGroup group = group(groupId, actor, true); newIdentity(request.syncId(), request.expectedVersion());
            recovery.prepareDependencies(groupId, Arrays.asList(request.fromAccountId(), request.toAccountId()), null, actor);
            Account from = account(groupId, request.fromAccountId(), true); Account to = account(groupId, request.toAccountId(), true);
            permissions.requireTransferCreate(groupId, from.getAccount_id(), to.getAccount_id(), actor); validateTransfer(request, from, to);
            if (transfers.existsBySyncId(request.syncId()) || journal.existsByEntitySyncId(request.syncId())) fail(HttpStatus.CONFLICT, "Transfer sync ID is already in use");
            Transfer transfer = transferService.createGroupTransfer(group, from, to, request.amount(), request.targetAmount(), request.dateTime(), request.description(), request.syncId(), actor);
            amount(from.getAmount(), from, false); amount(to.getAmount(), to, false); transfers.flush();
            TransferState state = state(transfer); audit(group, actor, "TRANSFER_CREATE", transfer.getId(), transfer.getSyncId(), from.getAccount_id(), to.getAccount_id(), null, state);
            return result(state, from, to);
        });
    }
    @Transactional
    public CompletedCommand updateTransfer(Long groupId, Long id, UUID commandId, TransferWrite request, User actor) {
        return execute(groupId, commandId, "UPDATE_TRANSFER", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true);
            recovery.prepareDependencies(groupId, Arrays.asList(request.fromAccountId(), request.toAccountId()), null, actor);
            GroupDeletionRecoveryService.Deleted deleted = null;
            Transfer transfer;
            if (transfers.findById(id).isEmpty()) {
                deleted = recovery.deletedOperation(groupId, "TRANSFER", id, request.expectedVersion(), true);
                transfer = recovery.restoreTransfer(deleted, actor);
            } else transfer = transfer(groupId, id);
            permissions.requireTransferChange(groupId, id, actor); version(request.expectedVersion(), transfer.getVersion(), state(transfer)); sameIdentity(request.syncId(), transfer.getSyncId());
            Account oldFrom = account(groupId, transfer.getFromAccount().getAccount_id(), true); Account oldTo = account(groupId, transfer.getToAccount().getAccount_id(), true);
            Account from = account(groupId, request.fromAccountId(), true); Account to = account(groupId, request.toAccountId(), true);
            permissions.requireAccountChange(groupId, from.getAccount_id(), transfer.getCreatedBy(), actor);
            permissions.requireAccountChange(groupId, to.getAccount_id(), transfer.getCreatedBy(), actor); validateTransfer(request, from, to);
            TransferState before = state(transfer);
            TransferService.TransferResult outcome = transferService.changeGroupTransfer(transfer, from, to, request.amount(), request.targetAmount(), request.dateTime(), request.description(), deleted == null);
            if (outcome != TransferService.TransferResult.SUCCESS) fail(HttpStatus.BAD_REQUEST, "Invalid transfer: " + outcome);
            for (Account account : List.of(oldFrom, oldTo, from, to)) amount(account.getAmount(), account, false);
            transfers.flush();
            if (deleted != null) recovery.finish(deleted, transfer, transfer.getVersion());
            TransferState after = state(transfer);
            audit(group, actor, deleted == null ? "TRANSFER_UPDATE" : "TRANSFER_RESTORE", id, transfer.getSyncId(), oldFrom.getAccount_id(), oldTo.getAccount_id(), before, after);
            // New endpoints are recorded separately in the JSON snapshot and returned balances.
            return result(after, oldFrom, oldTo, from, to);
        });
    }
    @Transactional
    public CompletedCommand deleteTransfer(Long groupId, Long id, UUID commandId, DeleteWrite request, User actor) {
        return execute(groupId, commandId, "DELETE_TRANSFER", id, request, actor, 200, () -> {
            BudgetGroup group = group(groupId, actor, true);
            if (transfers.findById(id).isEmpty()) {
                var deleted = recovery.deletedOperation(groupId, "TRANSFER", id, request.expectedVersion(), false);
                return result(new Deleted(id, deleted.version(), true));
            }
            Transfer transfer = transfer(groupId, id);
            permissions.requireTransferChange(groupId, id, actor);
            if (request.expectedVersion() != null && request.expectedVersion() >= 0 && request.expectedVersion() < transfer.getVersion()) {
                return result(new DeletionPrevented(id, transfer.getVersion(), false, "CHANGED_SINCE_DELETE_BASE", state(transfer)), transfer.getFromAccount(), transfer.getToAccount());
            }
            version(request.expectedVersion(), transfer.getVersion(), state(transfer));
            Account from = account(groupId, transfer.getFromAccount().getAccount_id(), true); Account to = account(groupId, transfer.getToAccount().getAccount_id(), true);
            TransferState before = state(transfer); transferService.deleteTransfer(transfer);
            amount(from.getAmount(), from, false); amount(to.getAmount(), to, false); transfers.flush();
            audit(group, actor, "TRANSFER_DELETE", id, transfer.getSyncId(), from.getAccount_id(), to.getAccount_id(), before, null);
            return result(new Deleted(id, request.expectedVersion(), true), from, to);
        });
    }
}
