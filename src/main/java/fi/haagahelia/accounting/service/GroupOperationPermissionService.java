package fi.haagahelia.accounting.service;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.GroupOperationPermissionResponse;
import fi.haagahelia.accounting.api.dto.GroupResponse;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;

@Service
public class GroupOperationPermissionService {
    private final GroupSubscriptionPolicy subscription;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository memberships;
    private final AccountRepository accounts;
    private final GroupAccountAccessRepository shares;
    private final GroupAccountOperationPermissionRepository permissions;
    private final EntryRepository entries;
    private final TransferRepository transfers;

    public GroupOperationPermissionService(BudgetGroupRepository groups, GroupMembershipRepository memberships,
            AccountRepository accounts, GroupAccountAccessRepository shares,
            GroupAccountOperationPermissionRepository permissions, EntryRepository entries, TransferRepository transfers, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.groups = groups;
        this.memberships = memberships;
        this.accounts = accounts;
        this.shares = shares;
        this.permissions = permissions;
        this.entries = entries;
        this.transfers = transfers;
    }

    private BudgetGroup lockGroup(Long groupId) {
        return groups.findByIdForUpdate(groupId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));
    }

    private GroupMembership requireMember(Long groupId, User user) {
        return memberships.findByGroup_IdAndUser(groupId, user)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Group access denied"));
    }

    private Account requireAccount(Long groupId, Long accountId) {
        Account account = accounts.findById(accountId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));
        if (account.getGroup() != null) {
            if (!groupId.equals(account.getGroup().getId())) denied();
        } else if (account.getUser() == null
                || !memberships.existsByGroup_IdAndUser(groupId, account.getUser())
                || shares.findAccess(groupId, accountId).isEmpty()) {
            denied();
        }
        return account;
    }

    private void requireManager(BudgetGroup group, Account account, GroupMembership actor) {
        if (account.getUser() != null) {
            if (!account.getUser().getId().equals(actor.getUser().getId())) denied();
        } else if (!group.getOwner().getId().equals(actor.getUser().getId())
                && actor.getRole() != GroupMemberRole.ADMIN) {
            denied();
        }
    }

    private static void denied() {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account operation access denied");
    }

    private GroupOperationPermissionResponse effective(Account account, GroupMembership member) {
        if (account.getUser() != null && account.getUser().getId().equals(member.getUser().getId())) {
            return new GroupOperationPermissionResponse(member.getUser().getId(), true, true);
        }
        return permissions.findPermission(member.getId(), account.getAccount_id())
            .map(p -> new GroupOperationPermissionResponse(member.getUser().getId(), p.isOwnOperations(), p.isOtherOperations()))
            .orElseGet(() -> new GroupOperationPermissionResponse(member.getUser().getId(), account.isGroupOwned(), false));
    }

    @Transactional
    public List<GroupOperationPermissionResponse> getPermissions(Long groupId, Long accountId, User actor) {
        BudgetGroup group = lockGroup(groupId);
        GroupMembership member = requireMember(groupId, actor);
        Account account = requireAccount(groupId, accountId);
        requireManager(group, account, member);
        return memberships.findByGroup_IdOrderByJoinedAtAscIdAsc(groupId).stream()
            .map(target -> effective(account, target)).toList();
    }

    @Transactional
    public GroupOperationPermissionResponse getMyPermissions(Long groupId, Long accountId, User actor) {
        BudgetGroup group = lockGroup(groupId);
        GroupMembership member = requireMember(groupId, actor);
        Account account = requireAccount(groupId, accountId);
        if (account.getArchivedAt() != null || subscription.response(group).mode() != GroupResponse.Mode.ACTIVE) {
            return new GroupOperationPermissionResponse(actor.getId(), false, false);
        }
        return effective(account, member);
    }

    @Transactional
    public GroupOperationPermissionResponse setPermissions(Long groupId, Long accountId, Long userId,
            Boolean ownOperations, Boolean otherOperations, User actor) {
        BudgetGroup group = lockGroup(groupId);
        GroupLifecycleService.requireActive(group);
        GroupMembership member = requireMember(groupId, actor);
        Account account = requireAccount(groupId, accountId);
        requireManager(group, account, member);
        if (ownOperations == null || otherOperations == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Both operation permissions are required");
        }
        GroupMembership target = memberships.findByGroup_IdAndUser_Id(groupId, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group member not found"));
        if (account.getUser() != null && account.getUser().getId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The personal account owner retains full access");
        }
        var current = effective(account, target);
        if ((ownOperations && !current.ownOperations()) || (otherOperations && !current.otherOperations())) {
            subscription.requireSubscription(group.getOwner().getId());
        }
        GroupAccountOperationPermission permission = permissions
            .findPermission(target.getId(), accountId)
            .orElseGet(() -> new GroupAccountOperationPermission(target, account, ownOperations, otherOperations));
        permission.setPermissions(ownOperations, otherOperations);
        permissions.save(permission);
        return effective(account, target);
    }

    // These checks hold the group lock until the caller's write transaction completes.
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCreate(Long groupId, Long accountId, User actor) {
        subscription.requireWritable(lockGroup(groupId));
        GroupMembership member = requireMember(groupId, actor);
        Account account = requireAccount(groupId, accountId);
        if (account.getArchivedAt() != null || !effective(account, member).ownOperations()) denied();
    }

    private void requireChange(Long groupId, Long accountId, Long createdByUserId, User actor) {
        subscription.requireWritable(lockGroup(groupId));
        GroupMembership member = requireMember(groupId, actor);
        Account account = requireAccount(groupId, accountId);
        GroupOperationPermissionResponse permission = effective(account, member);
        boolean own = actor.getId().equals(createdByUserId);
        if (account.getArchivedAt() != null || !(own ? permission.ownOperations() : permission.otherOperations())) denied();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireAccountChange(Long groupId, Long accountId, User persistedAuthor, User actor) {
        requireChange(groupId, accountId, persistedAuthor == null ? null : persistedAuthor.getId(), actor);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireEntryChange(Long groupId, Long entryId, User actor) {
        subscription.requireWritable(lockGroup(groupId));
        requireMember(groupId, actor);
        Entry entry = entries.findById(entryId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Entry not found"));
        requireChange(groupId, entry.getAccount().getAccount_id(),
            entry.getCreatedBy() == null ? null : entry.getCreatedBy().getId(), actor);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireTransferChange(Long groupId, Long transferId, User actor) {
        subscription.requireWritable(lockGroup(groupId));
        requireMember(groupId, actor);
        Transfer transfer = transfers.findById(transferId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transfer not found"));
        Long authorId = transfer.getCreatedBy() == null ? null : transfer.getCreatedBy().getId();
        requireChange(groupId, transfer.getFromAccount().getAccount_id(), authorId, actor);
        requireChange(groupId, transfer.getToAccount().getAccount_id(), authorId, actor);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireTransferCreate(Long groupId, Long fromAccountId, Long toAccountId, User actor) {
        requireCreate(groupId, fromAccountId, actor);
        requireCreate(groupId, toAccountId, actor);
    }
}
