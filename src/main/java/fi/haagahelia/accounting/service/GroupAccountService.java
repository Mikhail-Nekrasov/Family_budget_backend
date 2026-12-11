package fi.haagahelia.accounting.service;

import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.EntryResponse;
import fi.haagahelia.accounting.api.dto.GroupAccountResponse;
import fi.haagahelia.accounting.model.Account;
import fi.haagahelia.accounting.model.AccountPermission;
import fi.haagahelia.accounting.model.BudgetGroup;
import fi.haagahelia.accounting.model.EntryType;
import fi.haagahelia.accounting.model.GroupAccountAccess;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.AccountRepository;
import fi.haagahelia.accounting.repository.BudgetGroupRepository;
import fi.haagahelia.accounting.repository.GroupAccountAccessRepository;
import fi.haagahelia.accounting.repository.GroupMembershipRepository;
import fi.haagahelia.accounting.repository.GroupAccountOperationPermissionRepository;

@Service
public class GroupAccountService {
    private final GroupSubscriptionPolicy subscription;

    private final BudgetGroupRepository groupRepository;
    private final GroupMembershipRepository membershipRepository;
    private final AccountRepository accountRepository;
    private final GroupAccountAccessRepository accessRepository;
    private final PersonalShareService personalShares;
    private final GroupAccountOperationPermissionRepository operationPermissions;

    public GroupAccountService(
            BudgetGroupRepository groupRepository,
            GroupMembershipRepository membershipRepository,
            AccountRepository accountRepository,
            GroupAccountAccessRepository accessRepository,
            PersonalShareService personalShares,
            GroupAccountOperationPermissionRepository operationPermissions, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;

        this.groupRepository = groupRepository;
        this.membershipRepository = membershipRepository;
        this.accountRepository = accountRepository;
        this.accessRepository = accessRepository;
        this.personalShares = personalShares;
        this.operationPermissions = operationPermissions;
    }

    @Transactional
    public GroupAccountResponse setAccess(
            Long groupId,
            Long accountId,
            AccountPermission permission,
            User currentUser) {

        if (permission == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Permission is required"
            );
        }

        BudgetGroup group = groupRepository.findByIdForUpdate(groupId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Group not found"
            ));

        if (!membershipRepository.existsByGroup_IdAndUser(
                groupId, currentUser)) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Group access denied"
            );
        }

        GroupLifecycleService.requireActive(group);
        Account account = accountRepository.findById(accountId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Account not found"
            ));

        if (account.getUser() == null
                || !currentUser.getId().equals(account.getUser().getId())) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only the account owner can manage its group access"
            );
        }

        if (account.getArchivedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An archived account cannot be shared");
        }

        if (accessRepository.findAccess(groupId, accountId).isEmpty()
                && personalShares.wasShared(groupId, account.getSyncId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Use the versioned sharing API to reopen access");
        }

        var existing = accessRepository.findAccess(groupId, accountId);
        if (existing.isEmpty() || (permission == AccountPermission.EDIT && existing.get().getPermission() == AccountPermission.READ)) {
            subscription.requireSubscription(group.getOwner().getId());
        }
        GroupAccountAccess access = existing
            .orElseGet(() -> new GroupAccountAccess(
                group, account, permission
            ));

        access.setPermission(permission);
        accessRepository.save(access);

        return new GroupAccountResponse(
            group.getId(),
            account.getAccount_id(),
            account.getName(),
            account.getAmount(),
            account.getUser().getId(),
            access.getPermission(),
            account.getCurrencyCode(),
            account.getIconKey(),
            account.getArchivedAt()
        );
    }

    @Transactional(readOnly = true)
    public List<GroupAccountResponse> getAccounts(
            Long groupId, User currentUser) {

        if (!groupRepository.existsById(groupId)) {
            throw new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Group not found"
            );
        }

        if (!membershipRepository.existsByGroup_IdAndUser(
                groupId, currentUser)) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Group access denied"
            );
        }

        var hiddenBalances = personalShares.list(groupId, currentUser).stream()
            .filter(share -> share.active() && !share.balanceVisible() && !share.ownerId().equals(currentUser.getId()))
            .map(share -> share.accountId()).collect(java.util.stream.Collectors.toSet());
        return accessRepository.findSharedAccounts(groupId)
            .stream()
            .map(access -> {
                Account account = access.getAccount();

                return new GroupAccountResponse(
                    groupId,
                    account.getAccount_id(),
                    account.getName(),
                    hiddenBalances.contains(account.getAccount_id()) ? null : account.getAmount(),
                    account.getUser().getId(),
                    access.getPermission(),
                    account.getCurrencyCode(),
                    account.getIconKey(),
                    account.getArchivedAt()
                );
            })
            .toList();
    }

    @Transactional
    public void revokeAccess(
            Long groupId, Long accountId, User currentUser) {

        groupRepository.findByIdForUpdate(groupId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));

        Account account = accountRepository.findById(accountId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Account not found"
            ));

        if (account.getUser() == null
                || !currentUser.getId().equals(account.getUser().getId())) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only the account owner can manage its group access"
            );
        }

        operationPermissions.deleteForSharedAccount(groupId, accountId);
        accessRepository.findAccess(groupId, accountId)
            .ifPresent(accessRepository::delete);
    }

    @Transactional(readOnly = true)
    public Page<EntryResponse> getEntries(Long groupId, Long accountId, User currentUser,
            EntryType type, int page, int size) {
        return personalShares.legacyEntries(groupId, accountId, currentUser, type, page, size);
    }
}
