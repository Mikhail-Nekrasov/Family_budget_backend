package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.AccountRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
@Transactional
@lombok.RequiredArgsConstructor
public class BackupImportService {
    private final JdbcTemplate db;
    private final JsonMapper json;
    private final SyncCommandRepository receipts;
    private final SyncCommandService commands;
    private final AccountSyncService accounts;
    private final CategorySyncService categories;
    private final EntrySyncService entries;
    private final TransferSyncService transfers;
    private final AccountRepository accountRepo;
    private final PersonalSyncPolicy policy;

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Backup conflicts with current data");
    }

    // Ordinary creates retain their normal receipts. Only an explicit import can
    // use the owner's deletion snapshot to enter the versioned recovery path.
    private CompletedCommand apply(User user, UUID command, String kind, UUID id, Object request,
            Supplier<CompletedCommand> create, LongFunction<CompletedCommand> recover) {
        if (id == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Long owner = user.getId();
        receipts.lockUser(owner);
        String operation = "BACKUP_" + kind;
        var previous = receipts.findCompleted(owner, command);
        if (previous.isPresent() && !operation.equals(previous.get().operation())) return create.get();
        var rows = db.queryForList("""
            SELECT restore_snapshot::text FROM sync_tombstone
            WHERE user_id=? AND entity_type=? AND sync_id=? AND NOT restored FOR UPDATE
            """, String.class, owner, kind, id);
        if (rows.isEmpty() && previous.isEmpty()) return create.get();
        return commands.execute(owner, command, operation, request, 200, () -> {
            if (rows.size() != 1 || rows.get(0) == null) throw conflict();
            var old = json.readTree(rows.get(0));
            if (!old.path("version").isIntegralNumber()) throw conflict();
            if (request instanceof CreateAccountRequest a &&
                (!a.currencyCode().equals(old.path("currency_code").asString())
                 || a.amount() == null || !old.path("amount").isNumber()
                 || a.amount().compareTo(old.path("amount").decimalValue()) != 0)) throw conflict();
            if (request instanceof CreateCategoryRequest c &&
                (c.type() == null || !c.type().name().equals(old.path("type").asString()))) throw conflict();
            return json.readTree(recover.apply(old.path("version").longValue()).responseBody());
        });
    }

    public CompletedCommand account(User u, UUID command, CreateAccountRequest r) {
        return apply(u, command, "ACCOUNT", r.syncId(), r, () -> accounts.createAccount(command, r, u),
            v -> accounts.updateAccount(UUID.randomUUID(), new SyncUpdateAccountRequest(
                r.syncId(), v, r.name(), r.description(), r.iconKey()), u));
    }

    public CompletedCommand category(User u, UUID command, CreateCategoryRequest r) {
        return apply(u, command, "CATEGORY", r.syncId(), r, () -> categories.createCategory(command, r, u),
            v -> categories.updateCategory(UUID.randomUUID(), new SyncUpdateCategoryRequest(
                r.syncId(), v, r.name()), u));
    }

    public CompletedCommand entry(User u, UUID command, SyncCreateEntryRequest r) {
        return apply(u, command, "ENTRY", r.syncId(), r, () -> entries.createEntry(command, r, u),
            v -> entries.updateEntry(UUID.randomUUID(), new SyncUpdateEntryRequest(r.syncId(), v, r.title(),
                r.type(), r.amount(), r.dateTime(), r.description(), r.accountSyncId(), r.categorySyncId()), u));
    }

    public CompletedCommand transfer(User u, UUID command, SyncCreateTransferRequest r) {
        return apply(u, command, "TRANSFER", r.syncId(), r, () -> transfers.createTransfer(command, r, u),
            v -> transfers.updateTransfer(UUID.randomUUID(), new SyncUpdateTransferRequest(r.syncId(), v,
                r.fromAccountSyncId(), r.toAccountSyncId(), r.amount(), r.dateTime(), r.description(), r.targetAmount()), u));
    }

    public record History(UUID syncId, UUID accountSyncId, String currency, long deltaMinor,
                          Instant dateTime, String description) {}

    public CompletedCommand history(User u, UUID command, History r) {
        if (r.syncId() == null || r.accountSyncId() == null || r.dateTime() == null || r.deltaMinor() == 0
            || r.deltaMinor() < -9007199254740991L || r.deltaMinor() > 9007199254740991L
            || (r.description() != null && r.description().length() > 10000)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return commands.execute(u.getId(), command, "BACKUP_HISTORY", r, 201, () -> {
            var a = accountRepo.findOwnedBySyncId(r.accountSyncId(), u).orElseThrow(BackupImportService::conflict);
            policy.requirePrivateAccount(a);
            if (!a.getCurrencyCode().equals(r.currency()) || a.getArchivedAt() != null) throw conflict();
            if (!db.queryForList("SELECT 1 FROM sync_personal_entity WHERE user_id=? AND entity_type='TRANSFER' AND sync_id=?",
                    Integer.class, u.getId(), r.syncId()).isEmpty()) throw conflict();
            int scale = Currency.getInstance(a.getCurrencyCode()).getDefaultFractionDigits();
            BigDecimal delta = BigDecimal.valueOf(r.deltaMinor(), scale);
            var prior = a.getVersion();
            a.setAmount(a.getAmount().add(delta));
            accountRepo.flush();
            Long id = db.queryForObject("""
                INSERT INTO backup_transfer_history(user_id,account_id,sync_id,delta,occurred_at,description)
                VALUES(?,?,?,?,?,?) RETURNING id
                """, Long.class, u.getId(), a.getAccount_id(), r.syncId(), delta, Timestamp.from(r.dateTime()), r.description());
            db.update("INSERT INTO sync_change(user_id,entity_type,sync_id) VALUES(?,'TRANSFER',?)", u.getId(), r.syncId());
            return Map.of("id", java.util.Objects.requireNonNull(id), "version", 0, "syncId", r.syncId(),
                "accountVersionChanges", List.of(Map.of("accountSyncId", a.getSyncId(),
                    "previousVersion", prior, "version", a.getVersion())));
        });
    }
}
