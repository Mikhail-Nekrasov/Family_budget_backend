package fi.haagahelia.accounting.api;

import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.*;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.PersonalShareService;

@RestController
@RequestMapping("/api/groups/{groupId}/shared-accounts")
public class PersonalShareRestController {
    private final PersonalShareService shares;
    private final UserRepository users;
    public PersonalShareRestController(PersonalShareService shares, UserRepository users) {
        this.shares = shares; this.users = users;
    }
    private User actor(Authentication authentication) {
        User user = users.findByUsername(authentication.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found");
        return user;
    }
    private ResponseEntity<String> response(CompletedCommand command) {
        return ResponseEntity.status(command.responseStatus()).contentType(MediaType.APPLICATION_JSON).body(command.responseBody());
    }
    @PostMapping("/{shareId}/retained/{type}/{syncId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void correct(@PathVariable Long groupId, @PathVariable Long shareId, @PathVariable String type,
            @PathVariable UUID syncId, @RequestBody PersonalShareService.Correction change, Authentication authentication) {
        shares.correct(groupId,shareId,type,syncId,change,actor(authentication));
    }
    @GetMapping
    public List<Share> list(@PathVariable Long groupId, Authentication authentication) {
        return shares.list(groupId, actor(authentication));
    }
    @PostMapping("/source-accounts/{accountId}/commands/{commandId}")
    public ResponseEntity<String> open(@PathVariable Long groupId, @PathVariable Long accountId,
            @PathVariable UUID commandId, @RequestBody Open request, Authentication authentication) {
        return response(shares.open(groupId, accountId, commandId, request, actor(authentication)));
    }
    @PostMapping("/{shareId}/close/commands/{commandId}")
    public ResponseEntity<String> close(@PathVariable Long groupId, @PathVariable Long shareId,
            @PathVariable UUID commandId, Authentication authentication) {
        return response(shares.close(groupId, shareId, commandId, actor(authentication)));
    }
    @PutMapping("/{shareId}/balance-visibility")
    public Share setBalanceVisibility(@PathVariable Long groupId, @PathVariable Long shareId,
            @RequestBody BalanceVisibility request, Authentication authentication) {
        return shares.setBalanceVisibility(groupId, shareId, request.visible(), actor(authentication));
    }
    @PutMapping("/{shareId}/viewer-display")
    public AccountDisplay saveViewerDisplay(@PathVariable Long groupId, @PathVariable Long shareId,
            @RequestBody SaveAccountDisplay request, Authentication authentication) {
        return shares.saveViewerDisplay(groupId, shareId, request, actor(authentication));
    }
    @GetMapping("/{shareId}/operations")
    public PageResponse<Operation> operations(@PathVariable Long groupId, @PathVariable Long shareId,
            @RequestParam(defaultValue="false") boolean includeDeleted,
            @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size, Authentication authentication) {
        return shares.operations(groupId, shareId, actor(authentication), includeDeleted, page, size);
    }
}
