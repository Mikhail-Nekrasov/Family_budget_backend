package fi.haagahelia.accounting.api;

import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.DeleteWrite;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.*;

@RestController
@RequestMapping("/api/groups/{groupId}/cross-budget")
public class CrossBudgetRestController {
    private final CrossBudgetTransferService transfers;
    private final CrossBudgetEntryMoveService moves;
    private final UserRepository users;
    public CrossBudgetRestController(CrossBudgetTransferService transfers,CrossBudgetEntryMoveService moves,UserRepository users) {
        this.transfers=transfers; this.moves=moves; this.users=users;
    }
    private User actor(Authentication auth) {
        User actor=users.findByUsername(auth.getName());
        if(actor==null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"User not found"); return actor;
    }
    private ResponseEntity<String> response(CompletedCommand command) { return ResponseEntity.status(command.responseStatus()).contentType(MediaType.APPLICATION_JSON).body(command.responseBody()); }
    @PostMapping("/transfers/commands/{commandId}")
    public ResponseEntity<String> create(@PathVariable Long groupId,@PathVariable UUID commandId,@RequestBody TransferWrite request,Authentication auth) {
        return response(transfers.create(groupId,commandId,request,actor(auth)));
    }
    @GetMapping("/transfers")
    public fi.haagahelia.accounting.api.dto.PageResponse<TransferView> list(@PathVariable Long groupId,
            @RequestParam(defaultValue="false") boolean includeDeleted,@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size,Authentication auth) {
        return transfers.list(groupId,actor(auth),includeDeleted,page,size);
    }
    @GetMapping("/transfers/{syncId}")
    public TransferView get(@PathVariable Long groupId,@PathVariable UUID syncId,Authentication auth) { return transfers.get(groupId,syncId,actor(auth)); }
    @PutMapping("/transfers/{syncId}/commands/{commandId}")
    public ResponseEntity<String> update(@PathVariable Long groupId,@PathVariable UUID syncId,@PathVariable UUID commandId,@RequestBody TransferWrite request,Authentication auth) {
        return response(transfers.update(groupId,syncId,commandId,request,actor(auth)));
    }
    @PostMapping("/transfers/{syncId}/delete/commands/{commandId}")
    public ResponseEntity<String> delete(@PathVariable Long groupId,@PathVariable UUID syncId,@PathVariable UUID commandId,@RequestBody DeleteWrite request,Authentication auth) {
        return response(transfers.delete(groupId,syncId,commandId,request,actor(auth)));
    }
    @GetMapping("/entries/{syncId}/move-targets")
    public java.util.List<UUID> moveTargets(@PathVariable Long groupId, @PathVariable UUID syncId,
            @RequestParam java.time.Instant dateTime, Authentication auth) {
        return moves.targets(groupId, syncId, dateTime, actor(auth));
    }

    @GetMapping("/entries/{syncId}/move-target-options")
    public java.util.List<CrossBudgetEntryMoveService.MoveTarget> moveTargetOptions(@PathVariable Long groupId,
            @PathVariable UUID syncId, @RequestParam java.time.Instant dateTime, @RequestParam(required=false) Long sourceGroupId, Authentication auth) {
        return moves.targetOptions(groupId, syncId, dateTime, actor(auth), sourceGroupId);
    }

    @PostMapping("/entries/{syncId}/move/commands/{commandId}")
    public ResponseEntity<String> move(@PathVariable Long groupId,@PathVariable UUID syncId,@PathVariable UUID commandId,@RequestBody Move request,@RequestParam(required=false) Long sourceGroupId,Authentication auth) {
        return response(moves.move(groupId,syncId,commandId,request,actor(auth),sourceGroupId));
    }
}
