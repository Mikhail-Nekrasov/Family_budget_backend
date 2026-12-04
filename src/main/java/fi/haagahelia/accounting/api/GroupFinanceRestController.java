package fi.haagahelia.accounting.api;

import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.GroupFinanceService;

@RestController
@RequestMapping("/api/groups/{groupId}")
public class GroupFinanceRestController {
    private final GroupFinanceService finance;
    private final UserRepository users;
    public GroupFinanceRestController(GroupFinanceService finance, UserRepository users) {
        this.finance = finance; this.users = users;
    }
    private User actor(Authentication authentication) {
        User user = users.findByUsername(authentication.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found");
        return user;
    }
    private ResponseEntity<String> response(CompletedCommand command) {
        return ResponseEntity.status(command.responseStatus()).contentType(MediaType.APPLICATION_JSON).body(command.responseBody());
    }
    @GetMapping("/owned-accounts")
    public List<AccountState> accounts(@PathVariable Long groupId, Authentication authentication) {
        return finance.accounts(groupId, actor(authentication));
    }
    @GetMapping("/owned-categories")
    public List<CategoryState> categories(@PathVariable Long groupId, Authentication authentication) {
        return finance.categories(groupId, actor(authentication));
    }
    @GetMapping("/entries")
    public PageResponse<EntryState> entries(@PathVariable Long groupId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {
        return finance.entries(groupId, actor(authentication), page, size);
    }
    @GetMapping("/transfers")
    public PageResponse<TransferState> transfers(@PathVariable Long groupId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {
        return finance.transfers(groupId, actor(authentication), page, size);
    }
    @GetMapping("/financial-history")
    public PageResponse<AuditState> journal(@PathVariable Long groupId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {
        return finance.journal(groupId, actor(authentication), page, size);
    }
    @PostMapping("/owned-accounts/commands/{commandId}")
    public ResponseEntity<String> createAccount(@PathVariable Long groupId, @PathVariable UUID commandId,
            @RequestBody AccountWrite request, Authentication authentication) {
        return response(finance.createAccount(groupId, commandId, request, actor(authentication)));
    }
    @PutMapping("/owned-accounts/{id}/commands/{commandId}")
    public ResponseEntity<String> updateAccount(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody AccountWrite request, Authentication authentication) {
        return response(finance.updateAccount(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/owned-accounts/{id}/archive/commands/{commandId}")
    public ResponseEntity<String> archiveAccount(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody ArchiveWrite request, Authentication authentication) {
        return response(finance.archiveAccount(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/owned-accounts/{id}/delete/commands/{commandId}")
    public ResponseEntity<String> deleteAccount(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody DeleteWrite request, Authentication authentication) {
        return response(finance.deleteAccount(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/owned-accounts/{id}/balance/commands/{commandId}")
    public ResponseEntity<String> adjustBalance(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody BalanceWrite request, Authentication authentication) {
        return response(finance.adjustBalance(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/entries/commands/{commandId}")
    public ResponseEntity<String> createEntry(@PathVariable Long groupId, @PathVariable UUID commandId,
            @RequestBody EntryWrite request, Authentication authentication) {
        return response(finance.createEntry(groupId, commandId, request, actor(authentication)));
    }
    @PutMapping("/entries/{id}/commands/{commandId}")
    public ResponseEntity<String> updateEntry(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody EntryWrite request, Authentication authentication) {
        return response(finance.updateEntry(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/entries/{id}/delete/commands/{commandId}")
    public ResponseEntity<String> deleteEntry(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody DeleteWrite request, Authentication authentication) {
        return response(finance.deleteEntry(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/transfers/commands/{commandId}")
    public ResponseEntity<String> createTransfer(@PathVariable Long groupId, @PathVariable UUID commandId,
            @RequestBody TransferWrite request, Authentication authentication) {
        return response(finance.createTransfer(groupId, commandId, request, actor(authentication)));
    }
    @PutMapping("/transfers/{id}/commands/{commandId}")
    public ResponseEntity<String> updateTransfer(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody TransferWrite request, Authentication authentication) {
        return response(finance.updateTransfer(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/transfers/{id}/delete/commands/{commandId}")
    public ResponseEntity<String> deleteTransfer(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody DeleteWrite request, Authentication authentication) {
        return response(finance.deleteTransfer(groupId, id, commandId, request, actor(authentication)));
    }
}
