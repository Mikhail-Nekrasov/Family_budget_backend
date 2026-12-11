package fi.haagahelia.accounting.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.AccountResponse;
import fi.haagahelia.accounting.api.dto.CreateAccountRequest;
import fi.haagahelia.accounting.api.dto.SyncAccountArchiveRequest;
import fi.haagahelia.accounting.api.dto.SyncDeleteAccountRequest;
import fi.haagahelia.accounting.api.dto.SyncDeleteResponse;
import fi.haagahelia.accounting.api.dto.SyncUpdateAccountRequest;
import fi.haagahelia.accounting.model.Account;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.AccountRepository;
import fi.haagahelia.accounting.repository.SyncTombstoneRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;

@Service
public class AccountSyncService {

    private final SyncTombstoneRepository tombstones;
    private final SyncDependencyRecoveryService dependencies;
    private final PersonalSyncPolicy personalSyncPolicy;

    private final AccountService accountService;
    private final SyncCommandService syncCommandService;
    private final AccountRepository accountRepository;

    public AccountSyncService(
            AccountService accountService,
            SyncCommandService syncCommandService,
            AccountRepository accountRepository,
            PersonalSyncPolicy personalSyncPolicy,
            SyncTombstoneRepository tombstones,
            SyncDependencyRecoveryService dependencies) {

        this.tombstones = tombstones;
        this.dependencies = dependencies;
        this.personalSyncPolicy = personalSyncPolicy;

        this.accountService = accountService;
        this.syncCommandService = syncCommandService;
        this.accountRepository = accountRepository;
    }

    @Transactional
    public CompletedCommand createAccount(
            UUID commandId,
            CreateAccountRequest request,
            User currentUser) {

        UUID syncId = request.syncId();

        if (syncId == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Sync ID is required for synchronization"
            );
        }

        BigDecimal amount = request.amount();

        amount = amount == null
            ? BigDecimal.ZERO
            : amount.stripTrailingZeros();

        CreateAccountRequest normalized = new CreateAccountRequest(
            request.name(),
            amount,
            request.description(),
            syncId,
            request.currencyCode(),
            request.iconKey()
        );

        return syncCommandService.execute(
            currentUser.getId(),
            commandId,
            "CREATE_ACCOUNT",
            normalized,
            HttpStatus.CREATED.value(),
            () -> {
                Account account = new Account(
                    normalized.name(),
                    normalized.amount(),
                    normalized.description(),
                    currentUser
                );

                account.setCurrencyCode(normalized.currencyCode());
                account.setIconKey(normalized.iconKey());

                account.assignSyncId(syncId);

                Account saved = accountService.createAccount(
                    account, currentUser
                );

                return new AccountResponse(
                    saved.getAccount_id(),
                    saved.getName(),
                    saved.getAmount(),
                    saved.getDescription(),
                    saved.getSyncId(),
                    saved.getVersion(),
                    saved.getCurrencyCode(),
                    saved.getIconKey(),
                    saved.getArchivedAt()
                );
            }
        );
    }

    @Transactional
    public CompletedCommand updateAccount(
            UUID commandId,
            SyncUpdateAccountRequest request,
            User currentUser) {

        UUID syncId = request.syncId();
        Long expectedVersion = request.expectedVersion();

        if (syncId == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Account sync ID is required"
            );
        }

        if (expectedVersion == null || expectedVersion < 0) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "A non-negative expected version is required"
            );
        }

        return syncCommandService.execute(
            currentUser.getId(),
            commandId,
            "UPDATE_ACCOUNT",
            request,
            HttpStatus.OK.value(),
            () -> {
                Account account = findAccountForEdit(syncId, expectedVersion, currentUser, false);

                if (request.name() == null || request.name().isBlank()) {
                    throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Account name is required"
                    );
                }

                String iconKey = request.iconKey();

                if (iconKey != null) {
                    iconKey = iconKey.trim();

                    if (iconKey.isEmpty() || iconKey.length() > 64) {
                        throw new ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "Icon key must contain between 1 and 64 characters"
                        );
                    }

                    account.setIconKey(iconKey);
                }

                account.setName(request.name());
                account.setDescription(request.description());

                accountRepository.flush();

                return new AccountResponse(
                    account.getAccount_id(),
                    account.getName(),
                    account.getAmount(),
                    account.getDescription(),
                    account.getSyncId(),
                    account.getVersion(),
                    account.getCurrencyCode(),
                    account.getIconKey(),
                    account.getArchivedAt()
                );
            }
        );
    }

    @Transactional
    public CompletedCommand changeArchiveState(
            UUID commandId,
            SyncAccountArchiveRequest request,
            User currentUser) {

        UUID syncId = request.syncId();
        Long expectedVersion = request.expectedVersion();
        Boolean archived = request.archived();

        if (syncId == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Account sync ID is required"
            );
        }

        if (expectedVersion == null || expectedVersion < 0) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "A non-negative expected version is required"
            );
        }

        if (archived == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Archived state is required"
            );
        }

        return syncCommandService.execute(
            currentUser.getId(),
            commandId,
            "SET_ACCOUNT_ARCHIVE_STATE",
            request,
            HttpStatus.OK.value(),
            () -> {
                Account account = findAccountForEdit(syncId, expectedVersion, currentUser, true);

                boolean currentlyArchived = account.getArchivedAt() != null;

                if (archived.booleanValue() != currentlyArchived) {
                    account.setArchivedAt(
                        archived.booleanValue() ? Instant.now() : null
                    );
                }

                accountRepository.flush();

                return new AccountResponse(
                    account.getAccount_id(),
                    account.getName(),
                    account.getAmount(),
                    account.getDescription(),
                    account.getSyncId(),
                    account.getVersion(),
                    account.getCurrencyCode(),
                    account.getIconKey(),
                    account.getArchivedAt()
                );
            }
        );
    }

    private Account findAccountForEdit(UUID syncId, Long expectedVersion, User currentUser, boolean archiveStateOnly) {
        var existing = accountRepository.findOwnedBySyncId(syncId, currentUser);
        if (existing.isEmpty()) {
            var restored = dependencies.restoreEditedDependency(currentUser.getId(), "ACCOUNT", syncId, expectedVersion);
            return accountRepository.findById(restored.id()).orElseThrow();
        }
        Account account = existing.get();
        if (!archiveStateOnly) personalSyncPolicy.requirePrivateAccount(account);
        if (!expectedVersion.equals(account.getVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Account version conflict. Synchronize before retrying.");
        }
        return account;
    }

    @Transactional
    public CompletedCommand deleteAccount(
            UUID commandId,
            SyncDeleteAccountRequest request,
            User currentUser) {

        UUID syncId = request.syncId();
        Long expectedVersion = request.expectedVersion();

        if (syncId == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Account sync ID is required"
            );
        }

        if (expectedVersion == null || expectedVersion < 0) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "A non-negative expected version is required"
            );
        }

        return syncCommandService.execute(
            currentUser.getId(),
            commandId,
            "DELETE_ACCOUNT",
            request,
            HttpStatus.OK.value(),
            () -> {
                Account account = accountRepository.findOwnedBySyncId(
                    syncId, currentUser
                ).orElse(null);
                if (account == null) {
                    if (tombstones.accountWasDeleted(currentUser.getId(), syncId)) {
                        return new SyncDeleteResponse(syncId, true);
                    }
                    throw new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Account is unavailable for synchronization"
                    );
                }

                personalSyncPolicy.requirePrivateAccount(account);

                if (!expectedVersion.equals(account.getVersion())) {
                    throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "Account version conflict. Synchronize before retrying."
                    );
                }

                boolean deleted = accountService.deleteAccount(
                    account.getAccount_id(), currentUser
                );

                if (!deleted) {
                    throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "Account with entries or transfers cannot be deleted"
                    );
                }

                accountRepository.flush();

                return new SyncDeleteResponse(syncId, true);
            }
        );
    }
}