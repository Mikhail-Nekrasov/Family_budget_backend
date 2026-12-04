package fi.haagahelia.accounting.service;

import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.apple.itunes.storekit.model.Environment;
import com.apple.itunes.storekit.model.InAppOwnershipType;
import com.apple.itunes.storekit.model.Type;
import com.apple.itunes.storekit.verification.SignedDataVerifier;
import com.apple.itunes.storekit.verification.VerificationException;
import com.apple.itunes.storekit.verification.VerificationStatus;

@Service
public class AppStoreNotificationService {
    private final JdbcTemplate jdbc;
    private final AppStoreSubscriptionStatusService subscriptions;
    private final SignedDataVerifier verifier;
    private final Environment environment;
    private final String productId;
    private final boolean enabled;

    public AppStoreNotificationService(JdbcTemplate jdbc, AppStoreSubscriptionStatusService subscriptions,
            ObjectProvider<SignedDataVerifier> verifier,
            @Value("${budget.app-store.environment:PRODUCTION}") Environment environment,
            @Value("${budget.app-store.group-product-id:}") String productId,
            @Value("${budget.app-store.notifications-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.subscriptions = subscriptions;
        this.verifier = verifier.getIfAvailable();
        this.environment = environment;
        this.productId = productId;
        this.enabled = enabled;
    }

    @Transactional
    public void receive(String signedPayload) {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (verifier == null || productId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App Store notifications are unavailable");
        }
        if (signedPayload == null || signedPayload.isBlank() || signedPayload.length() > 65536) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid App Store notification");
        }

        try {
            var notification = verifier.verifyAndDecodeNotification(signedPayload);
            var data = notification.getData();
            if (data == null || data.getSignedTransactionInfo() == null) {
                return;
            }

            var transaction = verifier.verifyAndDecodeTransaction(data.getSignedTransactionInfo());
            String originalId = transaction.getOriginalTransactionId();
            if (transaction.getEnvironment() != environment || !productId.equals(transaction.getProductId())
                    || transaction.getType() != Type.AUTO_RENEWABLE_SUBSCRIPTION
                    || transaction.getInAppOwnershipType() != InAppOwnershipType.PURCHASED
                    || originalId == null || !originalId.matches("[0-9]{1,32}")) {
                return;
            }

            refreshOnce(notificationId(notification.getNotificationUUID()), originalId);
        } catch (VerificationException e) {
            HttpStatus status = e.getStatus() == VerificationStatus.RETRYABLE_VERIFICATION_FAILURE
                ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_REQUEST;
            throw new ResponseStatusException(status, "Could not verify the App Store notification");
        }
    }

    private UUID notificationId(String value) {
        try {
            if (value != null && value.length() == 36) {
                return UUID.fromString(value);
            }
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid App Store notification ID");
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid App Store notification ID");
    }

    private void refreshOnce(UUID notificationId, String originalId) {
        // Acquire the subscription lock before inserting its receipt, in the same order as manual refresh.
        Long userId = jdbc.query("""
            SELECT user_id FROM app_store_subscription_link
            WHERE environment = ? AND original_transaction_id = ?
            FOR UPDATE
            """, rs -> rs.next() ? rs.getLong(1) : null, environment.name(), originalId);
        if (userId == null) {
            return;
        }

        int inserted = jdbc.update("""
            INSERT INTO app_store_notification_receipt (notification_id, environment, original_transaction_id)
            VALUES (?, ?, ?)
            ON CONFLICT (notification_id) DO NOTHING
            """, notificationId, environment.name(), originalId);
        if (inserted == 1) {
            subscriptions.refresh(userId, originalId);
        }
    }
}
