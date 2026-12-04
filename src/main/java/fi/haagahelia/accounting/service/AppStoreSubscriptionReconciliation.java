package fi.haagahelia.accounting.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.apple.itunes.storekit.model.Environment;

@Component
@ConditionalOnProperty(name = {
    "budget.app-store.verification-enabled",
    "budget.app-store.status-refresh-enabled",
    "budget.app-store.reconciliation-enabled"
}, havingValue = "true")
class AppStoreSubscriptionReconciliation {
    private static final Logger log = LoggerFactory.getLogger(AppStoreSubscriptionReconciliation.class);

    private final JdbcTemplate jdbc;
    private final AppStoreSubscriptionStatusService subscriptions;
    private final String environment;

    AppStoreSubscriptionReconciliation(JdbcTemplate jdbc, AppStoreSubscriptionStatusService subscriptions,
            @Value("${budget.app-store.environment}") Environment environment) {
        this.jdbc = jdbc;
        this.subscriptions = subscriptions;
        this.environment = environment.name();
    }

    @Scheduled(initialDelayString = "${budget.app-store.reconciliation-delay-ms:300000}",
        fixedDelayString = "${budget.app-store.reconciliation-delay-ms:300000}")
    public void reconcile() {
        for (int i = 0; i < 10; i++) {
            Subscription subscription = claimDueSubscription();
            if (subscription == null) {
                return;
            }

            try {
                subscriptions.refresh(subscription.userId(), subscription.originalId());
            } catch (ResponseStatusException e) {
                log.warn("App Store subscription reconciliation failed with HTTP status {}", e.getStatusCode().value());
                return;
            }
        }
    }

    private Subscription claimDueSubscription() {
        // Commit a short retry delay before contacting Apple, even if this process stops mid-request.
        return jdbc.query("""
            WITH due AS (
                SELECT environment, original_transaction_id
                FROM app_store_subscription_link
                WHERE environment = ? AND next_reconciliation_at <= statement_timestamp()
                ORDER BY next_reconciliation_at, original_transaction_id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            UPDATE app_store_subscription_link link
            SET next_reconciliation_at = statement_timestamp() + INTERVAL '30 minutes'
            FROM due
            WHERE link.environment = due.environment AND link.original_transaction_id = due.original_transaction_id
            RETURNING link.user_id, link.original_transaction_id
            """, rs -> rs.next() ? new Subscription(rs.getLong(1), rs.getString(2)) : null, environment);
    }

    private record Subscription(long userId, String originalId) {}
}
