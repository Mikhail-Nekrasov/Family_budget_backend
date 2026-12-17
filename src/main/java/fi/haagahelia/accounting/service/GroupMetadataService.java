package fi.haagahelia.accounting.service;

import java.util.*;
import java.util.function.Supplier;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.GroupMetadataDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.json.JsonMapper;

@Service
public class GroupMetadataService {
    private final GroupSubscriptionPolicy subscription;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final AccountRepository accounts;
    private final CategoryRepository categories;
    private final EntryRepository entries;
    private final GroupAuditEventRepository journal;
    private final GroupDeletionRecoveryService recovery;
    private final SyncCommandService commands;
    private final JsonMapper json;
    private final GroupMetadataHistory history;
    private final PersonalShareService personalShares;

    public GroupMetadataService(BudgetGroupRepository groups, GroupMembershipRepository members,
            AccountRepository accounts, CategoryRepository categories, EntryRepository entries,
            GroupAuditEventRepository journal, GroupDeletionRecoveryService recovery, SyncCommandService commands, JsonMapper json, GroupMetadataHistory history, PersonalShareService personalShares, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.groups = groups; this.members = members; this.accounts = accounts; this.categories = categories;
        this.entries = entries; this.journal = journal; this.recovery = recovery; this.commands = commands; this.json = json; this.history = history; this.personalShares = personalShares;
    }
    private static void fail(HttpStatus status, String message) { throw new ResponseStatusException(status, message); }
    private BudgetGroup group(Long groupId, User actor, boolean manager, boolean lock) {
        BudgetGroup group = (lock ? groups.findByIdForUpdate(groupId) : groups.findById(groupId))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));
        if (lock) subscription.requireWritable(group);
        var member = members.findByGroup_IdAndUser(groupId, actor)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Group access denied"));
        if (manager && !group.getOwner().getId().equals(actor.getId()) && member.getRole() != GroupMemberRole.ADMIN) {
            fail(HttpStatus.FORBIDDEN, "Group management access denied");
        }
        return group;
    }
    private record Command(Long groupId, Long targetId, Object request) {}
    private CompletedCommand execute(Long groupId, Long targetId, UUID commandId, String action, Object request,
            User actor, int status, Supplier<?> write) {
        group(groupId, actor, true, true);
        if (commandId == null) fail(HttpStatus.BAD_REQUEST, "Command ID is required");
        return commands.execute(actor.getId(), commandId, "GROUP_" + action,
            new Command(groupId, targetId == null ? 0L : targetId, request), status, write);
    }
    private static void version(Long expected, Long actual, Object current) {
        if (expected == null || expected < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected version is required");
        if (!expected.equals(actual)) throw new GroupVersionConflictException(current);
    }
    private static String name(String value) {
        if (value == null || value.isBlank() || value.length() > 255) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Name must contain 1 to 255 characters");
        return value.strip();
    }
    private static void appearance(String color, String icon) {
        if (color != null && !color.matches("#[0-9A-F]{6}")) fail(HttpStatus.BAD_REQUEST, "Color must be an uppercase hexadecimal RGB value");
        if (icon != null && !icon.matches("[A-Za-z0-9_-]{1,64}")) fail(HttpStatus.BAD_REQUEST, "Invalid icon key");
    }
    private Category category(Long groupId, Long id) {
        Category category = categories.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Category not found"));
        if (category.getGroup() == null || !category.getGroup().getId().equals(groupId)) fail(HttpStatus.FORBIDDEN, "Group category access denied");
        return category;
    }
    private Account account(Long groupId, Long id) {
        Account account = accounts.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));
        if (account.getGroup() == null || !account.getGroup().getId().equals(groupId)) fail(HttpStatus.FORBIDDEN, "Group account access denied");
        return account;
    }
    private void audit(Long groupId, User actor, String action, Long id, UUID syncId, Long accountId, Object before, Object after) {
        history.record(groupId, actor, action, id, syncId, accountId, before, after);
    }
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void accountEvent(Long groupId, User actor, String action, AccountState before, AccountState after) {
        AccountState identity = after == null ? before : after;
        audit(groupId, actor, action, identity.id(), identity.syncId(), identity.id(), before, after);
    }
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void restoredAccountEvent(Long groupId, User actor, tools.jackson.databind.JsonNode before, AccountState after) {
        audit(groupId, actor, "ACCOUNT_RESTORE", after.id(), after.syncId(), after.id(), before, after);
    }

    @Transactional
    public CompletedCommand createCategory(Long groupId, UUID commandId, CategoryCreate request, User actor) {
        return execute(groupId, null, commandId, "CREATE_CATEGORY", request, actor, 201, () -> {
            if (request.syncId() == null || request.type() == null) fail(HttpStatus.BAD_REQUEST, "Sync ID and category type are required");
            appearance(request.color(), request.iconKey());
            if (categories.existsBySyncId(request.syncId()) || recovery.identityWasDeleted("CATEGORY", request.syncId())) fail(HttpStatus.CONFLICT, "Category sync ID is already in use");
            Category category = Category.forGroup(name(request.name()), request.type(), groups.getReferenceById(groupId), null);
            category.assignSyncId(request.syncId()); category.setGroupAppearance(request.color(), request.iconKey()); categories.saveAndFlush(category);
            CategoryState state = GroupMetadataStates.category(category);
            audit(groupId, actor, "CATEGORY_CREATE", state.id(), state.syncId(), null, null, state); return state;
        });
    }
    private record LoadedCategory(Category entity, GroupDeletionRecoveryService.Deleted deleted) {}
    private LoadedCategory editableCategory(Long groupId, Long id, Long expected) {
        if (categories.findById(id).isEmpty()) {
            var deleted = recovery.deletedMetadata(groupId, "CATEGORY", id, expected, true);
            return new LoadedCategory((Category) recovery.restoreMetadata(deleted), deleted);
        }
        Category category = category(groupId, id); version(expected, category.getVersion(), GroupMetadataStates.category(category));
        return new LoadedCategory(category, null);
    }
    @Transactional
    public CompletedCommand renameCategory(Long groupId, Long id, UUID commandId, CategoryRename request, User actor) {
        return execute(groupId, id, commandId, "RENAME_CATEGORY", request, actor, 200, () -> {
            LoadedCategory loaded = editableCategory(groupId, id, request.expectedVersion()); Category category = loaded.entity();
            CategoryState before = GroupMetadataStates.category(category);
            if (category.getDefaultKey() != null) {
                if (request.language() == null || !request.language().matches("[a-z]{2,3}")) fail(HttpStatus.BAD_REQUEST, "A lowercase language code is required");
                category.renameGroupDefault(request.language(), request.name() == null ? null : name(request.name()));
            } else category.setName(name(request.name()));
            categories.flush(); CategoryState after = GroupMetadataStates.category(category);
            audit(groupId, actor, loaded.deleted() == null ? "CATEGORY_RENAME" : "CATEGORY_RESTORE", id, category.getSyncId(), null,
                loaded.deleted() == null ? before : loaded.deleted().serverState(), after);
            return after;
        });
    }
    @Transactional
    public CompletedCommand categoryAppearance(Long groupId, Long id, UUID commandId, Appearance request, User actor) {
        return execute(groupId, id, commandId, "CATEGORY_APPEARANCE", request, actor, 200, () -> {
            appearance(request.color(), request.iconKey());
            LoadedCategory loaded = editableCategory(groupId, id, request.expectedVersion()); Category category = loaded.entity();
            CategoryState before = GroupMetadataStates.category(category);
            category.setGroupAppearance(request.color(), request.iconKey()); categories.flush(); CategoryState after = GroupMetadataStates.category(category);
            audit(groupId, actor, loaded.deleted() == null ? "CATEGORY_APPEARANCE" : "CATEGORY_RESTORE", id, category.getSyncId(), null,
                loaded.deleted() == null ? before : loaded.deleted().serverState(), after); return after;
        });
    }
    @Transactional
    public CompletedCommand deleteCategory(Long groupId, Long id, UUID commandId, DeleteWrite request, User actor) {
        return execute(groupId, id, commandId, "DELETE_CATEGORY", request, actor, 200, () -> {
            if (categories.findById(id).isEmpty()) {
                var deleted = recovery.deletedMetadata(groupId, "CATEGORY", id, request.expectedVersion(), false);
                return new Deleted(id, deleted.version(), true);
            }
            Category category = category(groupId, id); CategoryState before = GroupMetadataStates.category(category);
            if (request.expectedVersion() != null && request.expectedVersion() >= 0 && request.expectedVersion() < category.getVersion()) {
                return new DeletionPrevented(id, category.getVersion(), false, "CHANGED_SINCE_DELETE_BASE", before);
            }
            version(request.expectedVersion(), category.getVersion(), before);
            if (entries.existsByCategory(category) || personalShares.categoryUsed(groupId, category.getDefaultKey())) fail(HttpStatus.CONFLICT, "Category is used by existing operations");
            categories.delete(category); categories.flush();
            audit(groupId, actor, "CATEGORY_DELETE", id, category.getSyncId(), null, before, null);
            return new Deleted(id, request.expectedVersion(), true);
        });
    }
    @Transactional
    public CompletedCommand accountAppearance(Long groupId, Long id, UUID commandId, Appearance request, User actor) {
        return execute(groupId, id, commandId, "ACCOUNT_APPEARANCE", request, actor, 200, () -> {
            appearance(request.color(), request.iconKey());
            GroupDeletionRecoveryService.Deleted deleted = null; Account account;
            if (accounts.findById(id).isEmpty()) {
                deleted = recovery.deletedMetadata(groupId, "ACCOUNT", id, request.expectedVersion(), true);
                account = (Account) recovery.restoreMetadata(deleted);
            } else { account = account(groupId, id); version(request.expectedVersion(), account.getVersion(), GroupMetadataStates.account(account)); }
            if (account.getArchivedAt() != null) fail(HttpStatus.CONFLICT, "Account is archived");
            AccountState before = GroupMetadataStates.account(account);
            account.setGroupColor(request.color()); account.setIconKey(request.iconKey() == null ? "cash" : request.iconKey());
            accounts.flush(); AccountState after = GroupMetadataStates.account(account);
            audit(groupId, actor, deleted == null ? "ACCOUNT_APPEARANCE" : "ACCOUNT_RESTORE", id, account.getSyncId(), id,
                deleted == null ? before : deleted.serverState(), after); return after;
        });
    }
    @Transactional(readOnly = true)
    public PageResponse<AuditState> history(Long groupId, User actor, int page, int size) {
        group(groupId, actor, false, false);
        if (page < 0 || size < 1 || size > 100) fail(HttpStatus.BAD_REQUEST, "Invalid page or size");
        var result = journal.findByGroup_IdAndFinancialOrderByIdDesc(groupId, false, PageRequest.of(page, size))
            .map(e -> new AuditState(e.getId(), e.getActor().getId(), e.getActorUsername(), e.getOccurredAt(), e.getAction(), e.getEntityId(),
                e.getBeforeState() == null ? null : json.readTree(e.getBeforeState()), e.getAfterState() == null ? null : json.readTree(e.getAfterState())));
        return new PageResponse<>(result.getContent(), result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
    }
}
