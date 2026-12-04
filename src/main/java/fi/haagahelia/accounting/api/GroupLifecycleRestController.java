package fi.haagahelia.accounting.api;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.GroupResponse;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.GroupLifecycleService;
import fi.haagahelia.accounting.service.GroupLifecycleService.OwnershipOffer;

@RestController
@RequestMapping("/api/groups/{groupId}")
public class GroupLifecycleRestController {
    private final GroupLifecycleService lifecycle;
    private final UserRepository users;

    public GroupLifecycleRestController(GroupLifecycleService lifecycle, UserRepository users) {
        this.lifecycle = lifecycle;
        this.users = users;
    }

    public record OfferRequest(Long recipientId) {}
    public record ArchiveRequest(Boolean archived) {}

    @GetMapping("/ownership-offer")
    public OwnershipOffer offer(@PathVariable Long groupId, Authentication auth) {
        return lifecycle.offer(groupId, actor(auth));
    }

    @PostMapping("/ownership-offer")
    public OwnershipOffer propose(@PathVariable Long groupId, @RequestBody OfferRequest request, Authentication auth) {
        return lifecycle.propose(groupId, request.recipientId(), actor(auth));
    }

    @PostMapping("/ownership-offer/{offerId}/accept")
    public GroupResponse accept(@PathVariable Long groupId, @PathVariable UUID offerId, Authentication auth) {
        return lifecycle.accept(groupId, offerId, actor(auth));
    }

    @DeleteMapping("/ownership-offer/{offerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable Long groupId, @PathVariable UUID offerId, Authentication auth) {
        lifecycle.cancel(groupId, offerId, actor(auth));
    }

    @PutMapping("/archive")
    public GroupResponse archive(@PathVariable Long groupId, @RequestBody ArchiveRequest request, Authentication auth) {
        if (request.archived() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Archived flag is required");
        }
        return lifecycle.setArchived(groupId, request.archived(), actor(auth));
    }

    private User actor(Authentication auth) {
        User user = users.findByUsername(auth.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found");
        return user;
    }
}
