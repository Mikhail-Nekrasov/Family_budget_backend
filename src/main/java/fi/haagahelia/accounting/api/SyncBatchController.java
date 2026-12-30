package fi.haagahelia.accounting.api;

import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.service.BackupImportService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@lombok.RequiredArgsConstructor
public class SyncBatchController {
    private final JsonMapper mapper;
    private final AccountSyncRestController accounts;
    private final CategorySyncRestController categories;
    private final EntrySyncRestController entries;
    private final TransferSyncRestController transfers;
    private final BackupImportController backup;
    private final TimedPersonalSyncRestController timed;

    public record Command(UUID commandId, String action, String body) {}
    public record Batch(List<Command> commands) {}
    public record Result(UUID commandId, int status, String body) {}

    // Deliberately no outer transaction. The original services commit each mutation
    // and its replay receipt together, in wire order, under the authenticated user.
    @PostMapping("/api/sync/batch")
    public List<Result> submit(@RequestBody Batch batch, Authentication auth) {
        if (auth == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var commands = batch.commands();
        if (commands == null || commands.isEmpty() || commands.size() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var ids = new HashSet<UUID>();
        long size = 0;
        for (var c : commands) {
            if (c == null || c.commandId() == null || !ids.add(c.commandId())
                    || c.action() == null || c.body() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            size += c.body().length();
            if (size > 262144) throw new ResponseStatusException(HttpStatus.valueOf(413));
        }
        var results = new ArrayList<Result>(commands.size());
        for (var c : commands) {
            try {
                var response = execute(c.commandId(), c.action(), c.body(), auth);
                results.add(new Result(c.commandId(), response.getStatusCode().value(), response.getBody()));
            } catch (ResponseStatusException ex) {
                results.add(new Result(c.commandId(), ex.getStatusCode().value(), null));
            } catch (JacksonException ex) {
                results.add(new Result(c.commandId(), 400, null));
            } catch (RuntimeException ex) {
                // The client replays failed commands through the original endpoint
                // for domain-specific conflict details. Never expose exception text.
                results.add(new Result(c.commandId(), 500, null));
            }
        }
        return results;
    }

    private <T> T read(String body, Class<T> type) {
        T value = mapper.readValue(body, type);
        if (value == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return value;
    }

    private <T> TimedPersonalSyncRequest<T> timedBody(String body, Class<T> type) {
        TimedPersonalSyncRequest<T> value = mapper.readValue(body,
            mapper.getTypeFactory().constructParametricType(TimedPersonalSyncRequest.class, type));
        if (value == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return value;
    }

    private ResponseEntity<String> execute(UUID id, String action, String body, Authentication auth) {
        return switch (action) {
            case "POST accounts" ->
                accounts.createAccount(id, read(body, CreateAccountRequest.class), auth);
            case "POST backup/accounts" ->
                backup.account(id, read(body, CreateAccountRequest.class), auth);
            case "PUT accounts" ->
                accounts.updateAccount(id, read(body, SyncUpdateAccountRequest.class), auth);
            case "POST accounts/delete" ->
                accounts.deleteAccount(id, read(body, SyncDeleteAccountRequest.class), auth);
            case "POST accounts/archive-state" ->
                accounts.changeArchiveState(id, read(body, SyncAccountArchiveRequest.class), auth);
            case "POST categories" ->
                categories.createCategory(id, read(body, CreateCategoryRequest.class), auth);
            case "POST backup/categories" ->
                backup.category(id, read(body, CreateCategoryRequest.class), auth);
            case "PUT categories" ->
                categories.updateCategory(id, read(body, SyncUpdateCategoryRequest.class), auth);
            case "POST categories/delete" ->
                categories.deleteCategory(id, read(body, SyncDeleteCategoryRequest.class), auth);
            case "POST entries" ->
                entries.createEntry(id, read(body, SyncCreateEntryRequest.class), auth);
            case "POST backup/entries" ->
                backup.entry(id, read(body, SyncCreateEntryRequest.class), auth);
            case "POST timed/entries" ->
                timed.createEntry(id, timedBody(body, SyncCreateEntryRequest.class), auth);
            case "PUT entries" ->
                entries.updateEntry(id, read(body, SyncUpdateEntryRequest.class), auth);
            case "PUT timed/entries" ->
                timed.updateEntry(id, timedBody(body, SyncUpdateEntryRequest.class), auth);
            case "POST entries/delete" ->
                entries.deleteEntry(id, read(body, SyncDeleteEntryRequest.class), auth);
            case "POST timed/entries/delete" ->
                timed.deleteEntry(id, timedBody(body, SyncDeleteEntryRequest.class), auth);
            case "POST transfers" ->
                transfers.createTransfer(id, read(body, SyncCreateTransferRequest.class), auth);
            case "POST backup/transfers" ->
                backup.transfer(id, read(body, SyncCreateTransferRequest.class), auth);
            case "POST timed/transfers" ->
                timed.createTransfer(id, timedBody(body, SyncCreateTransferRequest.class), auth);
            case "PUT transfers" ->
                transfers.updateTransfer(id, read(body, SyncUpdateTransferRequest.class), auth);
            case "PUT timed/transfers" ->
                timed.updateTransfer(id, timedBody(body, SyncUpdateTransferRequest.class), auth);
            case "POST transfers/delete" ->
                transfers.deleteTransfer(id, read(body, SyncDeleteTransferRequest.class), auth);
            case "POST timed/transfers/delete" ->
                timed.deleteTransfer(id, timedBody(body, SyncDeleteTransferRequest.class), auth);
            case "POST backup/history" ->
                backup.history(id, read(body, BackupImportService.History.class), auth);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
    }
}
