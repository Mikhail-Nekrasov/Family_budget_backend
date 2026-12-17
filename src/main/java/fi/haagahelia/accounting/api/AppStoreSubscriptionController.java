package fi.haagahelia.accounting.api;

import java.util.UUID;
import java.time.OffsetDateTime;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.GroupSubscriptionAccess;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.AppStoreAccountTokenService;
import fi.haagahelia.accounting.service.AppStorePurchaseService;
import fi.haagahelia.accounting.service.AppStoreSubscriptionStatusService;
import fi.haagahelia.accounting.service.GroupSubscriptionPolicy;

@RestController
@RequestMapping("/api/subscriptions")
public class AppStoreSubscriptionController {
    private final UserRepository users;
    private final AppStoreAccountTokenService tokens;

    private final AppStorePurchaseService purchases;
    private final AppStoreSubscriptionStatusService statuses;
    private final GroupSubscriptionPolicy groupAccess;

    public AppStoreSubscriptionController(UserRepository users, AppStoreAccountTokenService tokens,
            AppStorePurchaseService purchases, AppStoreSubscriptionStatusService statuses, GroupSubscriptionPolicy groupAccess) {
        this.users = users;
        this.tokens = tokens;
        this.purchases = purchases;
        this.statuses = statuses;
        this.groupAccess = groupAccess;
    }

    @GetMapping("/group-access")
    public ResponseEntity<GroupSubscriptionAccess> groupAccess(Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(groupAccess.access(currentUser(authentication).getId()));
    }

    @PostMapping("/apple/account-token")
    public ResponseEntity<AccountToken> accountToken(Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new AccountToken(tokens.getOrCreate(currentUser(authentication).getId())));
    }

    @PostMapping("/apple/transactions")
    public ResponseEntity<Void> registerTransaction(Authentication authentication, @RequestBody SignedTransaction transaction) {
        purchases.register(currentUser(authentication).getId(), transaction.signedTransaction());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/apple/transactions/{originalId}/refresh")
    public ResponseEntity<SubscriptionStatus> refresh(Authentication authentication, @PathVariable String originalId) {
        var expiry = statuses.refresh(currentUser(authentication).getId(), originalId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SubscriptionStatus(expiry));
    }

    public record SubscriptionStatus(OffsetDateTime validUntil) {}

    private User currentUser(Authentication authentication) {
        User user = users.findByUsername(authentication.getName());
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found");
        }
        return user;
    }

    public record AccountToken(UUID appAccountToken) {}
    public record SignedTransaction(String signedTransaction) {}
}
