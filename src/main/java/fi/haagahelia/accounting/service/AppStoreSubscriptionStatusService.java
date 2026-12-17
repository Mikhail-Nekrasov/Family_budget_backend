package fi.haagahelia.accounting.service;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.stream.Stream;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.apple.itunes.storekit.client.APIException;
import com.apple.itunes.storekit.client.AppStoreServerAPIClient;
import com.apple.itunes.storekit.model.Environment;
import com.apple.itunes.storekit.model.InAppOwnershipType;
import com.apple.itunes.storekit.model.LastTransactionsItem;
import com.apple.itunes.storekit.model.Type;
import com.apple.itunes.storekit.verification.SignedDataVerifier;
import com.apple.itunes.storekit.verification.VerificationException;

@Service
public class AppStoreSubscriptionStatusService {
    private final JdbcTemplate jdbc;
    private final AppStoreServerAPIClient client;
    private final SignedDataVerifier verifier;
    private final String productId;
    private final Environment environment;
    private final String bundleId;

    public AppStoreSubscriptionStatusService(JdbcTemplate jdbc, ObjectProvider<AppStoreServerAPIClient> client,
            ObjectProvider<SignedDataVerifier> verifier, @Value("${budget.app-store.group-product-id:}") String productId,
            @Value("${budget.app-store.environment:PRODUCTION}") Environment environment,
            @Value("${budget.app-store.bundle-id:}") String bundleId) {
        this.jdbc = jdbc;
        this.client = client.getIfAvailable();
        this.verifier = verifier.getIfAvailable();
        this.productId = productId;
        this.environment = environment;
        this.bundleId = bundleId;
    }

    @Transactional
    public OffsetDateTime refresh(Long userId, String originalId) {
        if (client == null || verifier == null || productId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App Store status refresh is unavailable");
        }
        if (!originalId.matches("[0-9]{1,32}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid original transaction ID");
        }

        String environmentName = environment.name();
        // Keep overlapping refreshes of the same subscription in lookup order.
        UUID token = jdbc.query("""
            SELECT account.token FROM app_store_subscription_link link
            JOIN app_store_account_token account ON account.user_id = link.user_id
            WHERE link.environment = ? AND link.original_transaction_id = ? AND link.user_id = ?
            FOR UPDATE OF link
            """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, environmentName, originalId, userId);
        if (token == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "App Store subscription not found");
        }

        OffsetDateTime validUntil;
        try {
            var response = client.getAllSubscriptionStatuses(originalId, null);
            if (response.getEnvironment() != environment
                    || !Objects.equals(response.getBundleId(), bundleId) || response.getData() == null) {
                throw unavailable();
            }
            var matches = response.getData().stream()
                .flatMap(group -> Stream.ofNullable(group.getLastTransactions()).flatMap(transactions -> java.util.Objects.requireNonNull(transactions).stream()))
                .filter(item -> originalId.equals(item.getOriginalTransactionId()))
                .toList();
            if (matches.size() != 1) {
                throw unavailable();
            }
            validUntil = validUntil(matches.get(0), originalId, token);
        } catch (APIException | IOException | VerificationException e) {
            throw unavailable();
        }

        jdbc.update("""
            UPDATE app_store_subscription_link
            SET valid_until = ?, next_reconciliation_at = statement_timestamp() + INTERVAL '6 hours'
            WHERE environment = ? AND original_transaction_id = ? AND user_id = ?
            """, validUntil, environmentName, originalId, userId);
        return validUntil;
    }

    private OffsetDateTime validUntil(LastTransactionsItem item, String originalId, UUID token)
            throws VerificationException {
        if (item.getStatus() == null || item.getSignedTransactionInfo() == null) {
            throw unavailable();
        }
        var transaction = verifier.verifyAndDecodeTransaction(item.getSignedTransactionInfo());
        if (!originalId.equals(transaction.getOriginalTransactionId())
                || !token.equals(transaction.getAppAccountToken())
                || transaction.getType() != Type.AUTO_RENEWABLE_SUBSCRIPTION
                || transaction.getInAppOwnershipType() != InAppOwnershipType.PURCHASED) {
            throw unavailable();
        }
        if (!productId.equals(transaction.getProductId()) || transaction.getRevocationDate() != null) {
            return null;
        }
        Long expiry = switch (item.getStatus()) {
            case ACTIVE -> transaction.getExpiresDate();
            case BILLING_GRACE_PERIOD -> graceExpiry(item, originalId);
            case EXPIRED, BILLING_RETRY, REVOKED -> null;
        };
        return expiry == null ? null : Instant.ofEpochMilli(expiry).atOffset(ZoneOffset.UTC);
    }

    private Long graceExpiry(LastTransactionsItem item, String originalId) throws VerificationException {
        if (item.getSignedRenewalInfo() == null) {
            throw unavailable();
        }
        var renewal = verifier.verifyAndDecodeRenewalInfo(item.getSignedRenewalInfo());
        if (!originalId.equals(renewal.getOriginalTransactionId())
                || !productId.equals(renewal.getProductId()) || renewal.getGracePeriodExpiresDate() == null) {
            throw unavailable();
        }
        return renewal.getGracePeriodExpiresDate();
    }

    private ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not verify the current App Store subscription status");
    }
}
