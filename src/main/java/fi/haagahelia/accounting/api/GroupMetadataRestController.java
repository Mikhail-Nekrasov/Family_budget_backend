package fi.haagahelia.accounting.api;

import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.GroupMetadataDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.GroupMetadataService;

@RestController
@RequestMapping("/api/groups/{groupId}")
public class GroupMetadataRestController {
    private final GroupMetadataService metadata;
    private final UserRepository users;
    public GroupMetadataRestController(GroupMetadataService metadata, UserRepository users) {
        this.metadata = metadata; this.users = users;
    }
    private User actor(Authentication authentication) {
        User user = users.findByUsername(authentication.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found");
        return user;
    }
    private ResponseEntity<String> response(CompletedCommand command) {
        return ResponseEntity.status(command.responseStatus()).contentType(MediaType.APPLICATION_JSON).body(command.responseBody());
    }
    @GetMapping("/metadata-history")
    public PageResponse<AuditState> history(@PathVariable Long groupId, @RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size, Authentication authentication) {
        return metadata.history(groupId, actor(authentication), page, size);
    }
    @PostMapping("/owned-categories/commands/{commandId}")
    public ResponseEntity<String> createCategory(@PathVariable Long groupId, @PathVariable UUID commandId,
            @RequestBody CategoryCreate request, Authentication authentication) {
        return response(metadata.createCategory(groupId, commandId, request, actor(authentication)));
    }
    @PutMapping("/owned-categories/{id}/commands/{commandId}")
    public ResponseEntity<String> renameCategory(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody CategoryRename request, Authentication authentication) {
        return response(metadata.renameCategory(groupId, id, commandId, request, actor(authentication)));
    }
    @PostMapping("/owned-categories/{id}/delete/commands/{commandId}")
    public ResponseEntity<String> deleteCategory(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody DeleteWrite request, Authentication authentication) {
        return response(metadata.deleteCategory(groupId, id, commandId, request, actor(authentication)));
    }
    @PutMapping("/owned-categories/{id}/appearance/commands/{commandId}")
    public ResponseEntity<String> categoryAppearance(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody Appearance request, Authentication authentication) {
        return response(metadata.categoryAppearance(groupId, id, commandId, request, actor(authentication)));
    }
    @PutMapping("/owned-accounts/{id}/appearance/commands/{commandId}")
    public ResponseEntity<String> accountAppearance(@PathVariable Long groupId, @PathVariable Long id, @PathVariable UUID commandId,
            @RequestBody Appearance request, Authentication authentication) {
        return response(metadata.accountAppearance(groupId, id, commandId, request, actor(authentication)));
    }
}
