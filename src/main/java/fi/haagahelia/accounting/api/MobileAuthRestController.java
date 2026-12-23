package fi.haagahelia.accounting.api;

import java.util.UUID;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.RequestHeader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fi.haagahelia.accounting.api.dto.AuthResponse;
import fi.haagahelia.accounting.service.MobileRefreshTokenService;
import fi.haagahelia.accounting.service.UserDetailsServiceImpl;

@RestController
@RequestMapping("/api/auth/mobile")
public class MobileAuthRestController {

    private final MobileRefreshTokenService tokens;
    private final UserDetailsServiceImpl users;
    private final HttpSessionSecurityContextRepository contexts =
            new HttpSessionSecurityContextRepository();

    public MobileAuthRestController(MobileRefreshTokenService tokens, UserDetailsServiceImpl users) {
        this.tokens = tokens;
        this.users = users;
    }

    @PostMapping("/token")
    public ResponseEntity<TokenBody> issue(Authentication auth, HttpServletRequest request,
            @RequestHeader(value = "X-Installation-Id", required = false) UUID installation,
            @CookieValue(value = "fb_install", required = false) String cookie) {
        if (installation == null && cookie != null) {
            try {
                installation = UUID.fromString(cookie);
            } catch (IllegalArgumentException ignored) {
                // Replace a malformed cookie without blocking login.
            }
        }
        if (installation == null) installation = UUID.randomUUID();
        String token = tokens.issue(auth.getName(), request.getHeader("X-Device-Name"),
                installation, (String) request.getSession().getAttribute("mobile"),
                (Long) request.getSession().getAttribute("appleLoginMs"));
        var marker = ResponseCookie.from("fb_install", installation.toString())
                .path("/api/auth/mobile/token").secure(true).httpOnly(true).sameSite("Strict")
                .maxAge(java.time.Duration.ofDays(31)).build();
        request.getSession().setAttribute("mobile",MobileRefreshTokenService.hash(token));
        request.getSession().setAttribute("revision",tokens.revision(auth.getName()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("Set-Cookie", marker.toString())
                .body(new TokenBody(token));
    }

    public record Receipt(String digest) {}

    @PostMapping("/erased")
    public ResponseEntity<Boolean> erased(@RequestBody Receipt receipt) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(tokens.erasedReceipt(receipt.digest()));
    }

    @PostMapping("/restore")
    public ResponseEntity<AuthResponse> restore(@RequestBody TokenBody body,
            HttpServletRequest request, HttpServletResponse response) {
        if(tokens.erased(body.refreshToken())) return ResponseEntity.status(410).build();
        if(!MobileRefreshTokenService.validFormat(body.refreshToken())) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED);
        var user = users.loadUserByUsername(tokens.resolveUsername(body.refreshToken()));
        Long since = tokens.appleLoginMs(body.refreshToken());
        HttpSession previous = request.getSession(false);
        if (previous != null) previous.invalidate();

        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                user, null, user.getAuthorities()));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        request.getSession().setAttribute("appleLoginMs",since);
        request.getSession().setAttribute("mobile",MobileRefreshTokenService.hash(body.refreshToken()));
        request.getSession().setAttribute("revision",tokens.revision(user.getUsername()));

        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new AuthResponse(user.getUsername()));
    }

    @PostMapping("/revoke")
    public ResponseEntity<Void> revoke(@RequestBody TokenBody body) {
        tokens.revoke(body.refreshToken());
        return ResponseEntity.noContent().build();
    }

    public record TokenBody(String refreshToken) {
    }
}
