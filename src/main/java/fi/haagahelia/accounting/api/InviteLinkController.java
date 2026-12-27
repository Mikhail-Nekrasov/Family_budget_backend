package fi.haagahelia.accounting.api;

import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.InviteLinks;
import java.util.List;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/groups")
@lombok.RequiredArgsConstructor
public class InviteLinkController {
    private final UserRepository users;
    private final InviteLinks links;

    @GetMapping("/invite-links/inbox")
    public ResponseEntity<InviteLinks.Inbox> inbox(Authentication auth) {
        var user = actor(auth);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(links.inbox(user));
    }

    private User actor(Authentication auth) {
        User user = users.findByUsername(auth.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user;
    }

    @GetMapping("/{id}/invite-links")
    public List<InviteLinks.Link> list(@PathVariable long id, Authentication auth) {
        return links.list(id,actor(auth));
    }

    @PostMapping("/{id}/invite-links")
    public ResponseEntity<InviteLinks.Created> create(@PathVariable long id, Authentication auth) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(links.create(id,actor(auth)));
    }

    public record Token(String token) {}
    @PostMapping("/invite-links/preview")
    public InviteLinks.Preview preview(@RequestBody Token body, Authentication auth) {
        return links.open(body.token(),actor(auth),false);
    }

    @PostMapping("/invite-links/join")
    public InviteLinks.Preview join(@RequestBody Token body, Authentication auth) {
        return links.open(body.token(),actor(auth),true);
    }

    public record Decision(boolean approve, Long applicant) {}
    @PostMapping("/{id}/invite-links/{link}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decide(@PathVariable long id, @PathVariable long link,
                       @RequestBody Decision body, Authentication auth) {
        links.decide(id,link,actor(auth),body.approve(),body.applicant());
    }
}
