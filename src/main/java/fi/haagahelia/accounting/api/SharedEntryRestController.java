package fi.haagahelia.accounting.api;

import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.SharedEntryDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.DeleteWrite;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.SharedEntryService;

@RestController
@RequestMapping("/api/groups/{groupId}/shared-accounts/{shareId}")
public class SharedEntryRestController {
    private final SharedEntryService entries;
    private final UserRepository users;
    public SharedEntryRestController(SharedEntryService entries,UserRepository users) { this.entries=entries; this.users=users; }
    private User actor(Authentication authentication) {
        User actor=users.findByUsername(authentication.getName());
        if(actor==null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"User not found");
        return actor;
    }
    private ResponseEntity<String> response(CompletedCommand command) {
        return ResponseEntity.status(command.responseStatus()).contentType(MediaType.APPLICATION_JSON).body(command.responseBody());
    }
    @GetMapping("/entry-categories")
    public List<CategoryChoice> categories(@PathVariable Long groupId,@PathVariable Long shareId,Authentication auth) {
        return entries.categories(groupId,shareId,actor(auth));
    }
    @PostMapping("/entries/commands/{commandId}")
    public ResponseEntity<String> create(@PathVariable Long groupId,@PathVariable Long shareId,@PathVariable UUID commandId,
            @RequestBody Write request,Authentication auth) {
        return response(entries.create(groupId,shareId,commandId,request,actor(auth)));
    }
    @PutMapping("/entries/{syncId}/commands/{commandId}")
    public ResponseEntity<String> update(@PathVariable Long groupId,@PathVariable Long shareId,@PathVariable UUID syncId,@PathVariable UUID commandId,
            @RequestBody Write request,Authentication auth) {
        return response(entries.update(groupId,shareId,syncId,commandId,request,actor(auth)));
    }
    @PostMapping("/entries/{syncId}/delete/commands/{commandId}")
    public ResponseEntity<String> delete(@PathVariable Long groupId,@PathVariable Long shareId,@PathVariable UUID syncId,@PathVariable UUID commandId,
            @RequestBody DeleteWrite request,Authentication auth) {
        return response(entries.delete(groupId,shareId,syncId,commandId,request,actor(auth)));
    }
}
