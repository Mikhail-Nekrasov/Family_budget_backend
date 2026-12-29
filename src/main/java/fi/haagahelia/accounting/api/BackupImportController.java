package fi.haagahelia.accounting.api;

import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.BackupImportService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/sync/backup")
@lombok.RequiredArgsConstructor
public class BackupImportController {
    private final UserRepository users;
    private final BackupImportService imports;

    private User owner(Authentication auth) {
        User user = users.findByUsername(auth.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user;
    }

    private ResponseEntity<String> reply(CompletedCommand result) {
        return ResponseEntity.status(result.responseStatus()).contentType(MediaType.APPLICATION_JSON)
            .body(result.responseBody());
    }

    @PostMapping("/accounts/{command}")
    public ResponseEntity<String> account(@PathVariable("command") UUID command,
            @RequestBody CreateAccountRequest request, Authentication auth) {
        return reply(imports.account(owner(auth), command, request));
    }

    @PostMapping("/categories/{command}")
    public ResponseEntity<String> category(@PathVariable("command") UUID command,
            @RequestBody CreateCategoryRequest request, Authentication auth) {
        return reply(imports.category(owner(auth), command, request));
    }

    @PostMapping("/entries/{command}")
    public ResponseEntity<String> entry(@PathVariable("command") UUID command,
            @RequestBody SyncCreateEntryRequest request, Authentication auth) {
        return reply(imports.entry(owner(auth), command, request));
    }

    @PostMapping("/transfers/{command}")
    public ResponseEntity<String> transfer(@PathVariable("command") UUID command,
            @RequestBody SyncCreateTransferRequest request, Authentication auth) {
        return reply(imports.transfer(owner(auth), command, request));
    }

    @PostMapping("/history/{command}")
    public ResponseEntity<String> history(@PathVariable("command") UUID command,
            @RequestBody BackupImportService.History request, Authentication auth) {
        return reply(imports.history(owner(auth), command, request));
    }
}
