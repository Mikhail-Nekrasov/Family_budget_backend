package fi.haagahelia.accounting.api;

import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.UserAvatars;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/avatars")
@lombok.RequiredArgsConstructor
public class AvatarController {
    private final UserRepository users;
    private final UserAvatars avatars;

    private User actor(Authentication auth) {
        User user = users.findByUsername(auth.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user;
    }

    private ResponseEntity<Map<String,String>> result(Map<String,String> data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    @GetMapping
    public ResponseEntity<Map<String,String>> versions(Authentication auth) {
        return result(avatars.versions(actor(auth).getId()));
    }

    @PostMapping("/images")
    public ResponseEntity<Map<String,String>> images(Authentication auth, @RequestBody List<UUID> versions) {
        return result(avatars.images(actor(auth).getId(), versions));
    }

    @PutMapping(value="/me", consumes="text/plain")
    public ResponseEntity<Map<String,String>> save(Authentication auth, @RequestHeader("X-Avatar-Version") String version,
            HttpServletRequest request) throws IOException {
        var user = actor(auth);
        byte[] body = request.getInputStream().readNBytes(100001);
        if (body.length > 100000) throw new ResponseStatusException(HttpStatus.valueOf(413));
        return result(avatars.change(user, version, new String(body, StandardCharsets.US_ASCII)));
    }

    @DeleteMapping("/me")
    public ResponseEntity<Map<String,String>> remove(Authentication auth, @RequestHeader("X-Avatar-Version") String version) {
        return result(avatars.change(actor(auth), version, null));
    }
}
