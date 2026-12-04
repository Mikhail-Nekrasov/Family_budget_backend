package fi.haagahelia.accounting.api;

import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import fi.haagahelia.accounting.service.*;

@RestController
@RequestMapping("/api/sync/timed")
public class TimedPersonalSyncRestController {
    private final EntrySyncService entries;
    private final TransferSyncService transfers;
    private final UserRepository users;
    private final PersonalEventTimeQueryService times;
    public TimedPersonalSyncRestController(EntrySyncService entries, TransferSyncService transfers, UserRepository users, PersonalEventTimeQueryService times) {
        this.entries=entries; this.transfers=transfers; this.users=users; this.times=times;
    }
    private User actor(Authentication authentication) {
        User user=users.findByUsername(authentication.getName());
        if(user==null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"User not found");
        return user;
    }
    private EventTime time(TimedPersonalSyncRequest<?> request) {
        if(request.mutation()==null || request.eventTime()==null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Mutation and eventTime are required");
        return request.eventTime();
    }
    private ResponseEntity<String> response(CompletedCommand command) {
        return ResponseEntity.status(command.responseStatus()).contentType(MediaType.APPLICATION_JSON).body(command.responseBody());
    }
    @GetMapping("/creation-times/{entityType}/{syncId}")
    public PersonalEventTimeQueryService.CreationTime creationTime(@PathVariable String entityType,
            @PathVariable UUID syncId, Authentication auth) {
        return times.get(entityType,syncId,actor(auth));
    }
    @PostMapping("/entries/{commandId}")
    public ResponseEntity<String> createEntry(@PathVariable UUID commandId, @RequestBody TimedPersonalSyncRequest<SyncCreateEntryRequest> request, Authentication auth) {
        EventTime time=time(request); return response(entries.createEntry(commandId,request.mutation(),actor(auth),time));
    }
    @PutMapping("/entries/{commandId}")
    public ResponseEntity<String> updateEntry(@PathVariable UUID commandId, @RequestBody TimedPersonalSyncRequest<SyncUpdateEntryRequest> request, Authentication auth) {
        EventTime time=time(request); return response(entries.updateEntry(commandId,request.mutation(),actor(auth),time));
    }
    @PostMapping("/entries/{commandId}/delete")
    public ResponseEntity<String> deleteEntry(@PathVariable UUID commandId, @RequestBody TimedPersonalSyncRequest<SyncDeleteEntryRequest> request, Authentication auth) {
        EventTime time=time(request); return response(entries.deleteEntry(commandId,request.mutation(),actor(auth),time));
    }
    @PostMapping("/transfers/{commandId}")
    public ResponseEntity<String> createTransfer(@PathVariable UUID commandId, @RequestBody TimedPersonalSyncRequest<SyncCreateTransferRequest> request, Authentication auth) {
        EventTime time=time(request); return response(transfers.createTransfer(commandId,request.mutation(),actor(auth),time));
    }
    @PutMapping("/transfers/{commandId}")
    public ResponseEntity<String> updateTransfer(@PathVariable UUID commandId, @RequestBody TimedPersonalSyncRequest<SyncUpdateTransferRequest> request, Authentication auth) {
        EventTime time=time(request); return response(transfers.updateTransfer(commandId,request.mutation(),actor(auth),time));
    }
    @PostMapping("/transfers/{commandId}/delete")
    public ResponseEntity<String> deleteTransfer(@PathVariable UUID commandId, @RequestBody TimedPersonalSyncRequest<SyncDeleteTransferRequest> request, Authentication auth) {
        EventTime time=time(request); return response(transfers.deleteTransfer(commandId,request.mutation(),actor(auth),time));
    }
}
