package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.apple.itunes.storekit.client.AppStoreServerAPIClient;
import com.apple.itunes.storekit.model.Environment;
import com.apple.itunes.storekit.model.Data;
import com.apple.itunes.storekit.model.ResponseBodyV2DecodedPayload;
import com.apple.itunes.storekit.model.JWSRenewalInfoDecodedPayload;
import com.apple.itunes.storekit.model.LastTransactionsItem;
import com.apple.itunes.storekit.model.Status;
import com.apple.itunes.storekit.model.StatusResponse;
import com.apple.itunes.storekit.model.SubscriptionGroupIdentifierItem;
import com.apple.itunes.storekit.model.InAppOwnershipType;
import com.apple.itunes.storekit.model.JWSTransactionDecodedPayload;
import com.apple.itunes.storekit.model.Type;
import com.apple.itunes.storekit.verification.SignedDataVerifier;
import com.apple.itunes.storekit.verification.VerificationException;
import com.apple.itunes.storekit.verification.VerificationStatus;

import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.service.AppStoreAccountTokenService;
import fi.haagahelia.accounting.service.GroupService;
import org.springframework.web.server.ResponseStatusException;

@TestPropertySource(properties = {
    "budget.app-store.group-product-id=family.group",
    "budget.app-store.environment=SANDBOX",
    "budget.app-store.notifications-enabled=true",
    "budget.app-store.bundle-id=family.budget",
    "budget.groups.subscription-enforced=true"
})
@org.springframework.context.annotation.Import(fi.haagahelia.accounting.service.AppStoreReconciliationTestConfig.class)
class AppStorePurchaseApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @MockitoBean private SignedDataVerifier verifier;
    @Autowired private AppStoreAccountTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Runnable reconciliation;
    @Autowired private GroupService groups;
    @MockitoBean private AppStoreServerAPIClient apple;

    @Test
    void registersOnlyVerifiedPurchasesBelongingToTheCurrentAccount() throws Exception {
        User other = createUser("other_buyer");
        tokens.getOrCreate(other.getId());
        var transaction = new JWSTransactionDecodedPayload()
            .environment(Environment.SANDBOX)
            .originalTransactionId("12345")
            .productId("family.group")
            .type(Type.AUTO_RENEWABLE_SUBSCRIPTION)
            .inAppOwnershipType(InAppOwnershipType.PURCHASED)
            .appAccountToken(tokens.getOrCreate(owner.getId()));

        when(verifier.verifyAndDecodeTransaction("verified")).thenReturn(transaction);
        when(verifier.verifyAndDecodeTransaction("forged"))
            .thenThrow(new VerificationException(VerificationStatus.VERIFICATION_FAILURE));
        when(verifier.verifyAndDecodeTransaction("retry"))
            .thenThrow(new VerificationException(VerificationStatus.RETRYABLE_VERIFICATION_FAILURE));

        submit(other, "verified", 403);
        submit(owner, "forged", 400);
        submit(owner, "retry", 503);
        submit(owner, "verified", 204);
        submit(owner, "verified", 204);
        submit(other, "verified", 403);
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM app_store_subscription_link WHERE user_id = ?
            """, Integer.class, owner.getId()));
        assertEquals(0, jdbc.queryForObject("""
            SELECT COUNT(*) FROM group_subscription_entitlement WHERE user_id = ?
            """, Integer.class, owner.getId()));
    }

    @Test
    void refreshAppliesExpiryGraceAndRevocationWithoutClearingAccessOnLookupFailure() throws Exception {
        String original = "65432";
        String path = "/api/subscriptions/apple/transactions/" + original + "/refresh";
        var token = tokens.getOrCreate(owner.getId());
        jdbc.update("""
            INSERT INTO app_store_subscription_link (environment, original_transaction_id, user_id)
            VALUES ('SANDBOX', ?, ?)
            """, original, owner.getId());
        long expiry = Instant.now().plusSeconds(3600).toEpochMilli();
        var transaction = new JWSTransactionDecodedPayload().environment(Environment.SANDBOX)
            .originalTransactionId(original).appAccountToken(token).productId("family.group")
            .type(Type.AUTO_RENEWABLE_SUBSCRIPTION).inAppOwnershipType(InAppOwnershipType.PURCHASED)
            .expiresDate(expiry);
        when(verifier.verifyAndDecodeTransaction("verified")).thenReturn(transaction);
        when(verifier.verifyAndDecodeRenewalInfo("renewal")).thenReturn(new JWSRenewalInfoDecodedPayload()
            .originalTransactionId(original).productId("family.group").gracePeriodExpiresDate(expiry + 3600000));
        var item = new LastTransactionsItem().originalTransactionId(original).signedTransactionInfo("verified")
            .signedRenewalInfo("renewal").status(Status.ACTIVE);
        var response = new StatusResponse().bundleId("family.budget").environment(Environment.SANDBOX)
            .data(List.of(new SubscriptionGroupIdentifierItem().lastTransactions(List.of(item))));
        when(apple.getAllSubscriptionStatuses(original, null)).thenReturn(response);

        var stranger = createUser("stranger_status");
        mockMvc.perform(post(path).with(user(stranger.getUsername())).with(csrf())).andExpect(status().isNotFound());
        assertThrows(ResponseStatusException.class, () -> groups.createGroup("Before refresh", owner));
        refresh(path, 200);
        long groupId = groups.createGroup("After refresh", owner).id();
        assertEquals("ACTIVE", groups.getGroup(groupId, owner).mode().name());

        item.status(Status.BILLING_GRACE_PERIOD);
        refresh(path, 200);
        assertEquals(expiry + 3600000, jdbc.queryForObject("""
            SELECT valid_until FROM app_store_subscription_link WHERE original_transaction_id = ?
            """, java.time.OffsetDateTime.class, original).toInstant().toEpochMilli());

        when(apple.getAllSubscriptionStatuses(original, null)).thenThrow(new IOException());
        refresh(path, 502);
        assertEquals("ACTIVE", groups.getGroup(groupId, owner).mode().name());

        org.mockito.Mockito.doReturn(response).when(apple).getAllSubscriptionStatuses(original, null);
        item.status(Status.REVOKED);
        refresh(path, 200);
        assertEquals("READ_ONLY", groups.getGroup(groupId, owner).mode().name());
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void notificationsRetryFailedRefreshAndDeduplicateSuccessfulDelivery() throws Exception {
        String original = "65433";
        try {
            var token = tokens.getOrCreate(owner.getId());
            jdbc.update("""
                INSERT INTO app_store_subscription_link (environment, original_transaction_id, user_id, valid_until)
                VALUES ('SANDBOX', ?, ?, statement_timestamp() + interval '1 day')
                """, original, owner.getId());
            var transaction = new JWSTransactionDecodedPayload().environment(Environment.SANDBOX)
                .originalTransactionId(original).appAccountToken(token).productId("family.group")
                .type(Type.AUTO_RENEWABLE_SUBSCRIPTION).inAppOwnershipType(InAppOwnershipType.PURCHASED);
            when(verifier.verifyAndDecodeTransaction("verified")).thenReturn(transaction);
            when(verifier.verifyAndDecodeNotification("forged"))
                .thenThrow(new VerificationException(VerificationStatus.VERIFICATION_FAILURE));
            var notification = new ResponseBodyV2DecodedPayload()
                .notificationUUID(java.util.UUID.randomUUID().toString()).data(new Data().signedTransactionInfo("verified"));
            when(verifier.verifyAndDecodeNotification("refund")).thenReturn(notification);
            var item = new LastTransactionsItem().originalTransactionId(original).signedTransactionInfo("verified")
                .status(Status.REVOKED);
            var response = new StatusResponse().bundleId("family.budget").environment(Environment.SANDBOX)
                .data(List.of(new SubscriptionGroupIdentifierItem().lastTransactions(List.of(item))));
            when(apple.getAllSubscriptionStatuses(original, null)).thenThrow(new IOException()).thenReturn(response);

            notifyApple("forged", 400);
            notifyApple("refund", 502);
            assertEquals(true, hasStoredAccess(original));
            notifyApple("refund", 204);
            notifyApple("refund", 204);
            assertEquals(false, hasStoredAccess(original));
            verify(apple, times(2)).getAllSubscriptionStatuses(original, null);
        } finally {
            userRepository.deleteById(owner.getId());
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void reconciliationUpdatesAccessAndDoesNotImmediatelyRetryAnAppleOutage() throws Exception {
        String original = "65434";
        try {
            var token = tokens.getOrCreate(owner.getId());
            jdbc.update("""
                INSERT INTO app_store_subscription_link (environment, original_transaction_id, user_id, valid_until)
                VALUES ('SANDBOX', ?, ?, statement_timestamp() + interval '1 day')
                """, original, owner.getId());
            var transaction = new JWSTransactionDecodedPayload().environment(Environment.SANDBOX)
                .originalTransactionId(original).appAccountToken(token).productId("family.group")
                .type(Type.AUTO_RENEWABLE_SUBSCRIPTION).inAppOwnershipType(InAppOwnershipType.PURCHASED);
            when(verifier.verifyAndDecodeTransaction("verified")).thenReturn(transaction);
            var item = new LastTransactionsItem().originalTransactionId(original).signedTransactionInfo("verified")
                .status(Status.REVOKED);
            var response = new StatusResponse().bundleId("family.budget").environment(Environment.SANDBOX)
                .data(List.of(new SubscriptionGroupIdentifierItem().lastTransactions(List.of(item))));
            when(apple.getAllSubscriptionStatuses(original, null)).thenThrow(new IOException()).thenReturn(response);

            reconciliation.run();
            reconciliation.run();
            verify(apple, times(1)).getAllSubscriptionStatuses(original, null);
            assertEquals(true, hasStoredAccess(original));

            jdbc.update("""
                UPDATE app_store_subscription_link SET next_reconciliation_at = statement_timestamp()
                WHERE original_transaction_id = ?
                """, original);
            reconciliation.run();
            reconciliation.run();
            verify(apple, times(2)).getAllSubscriptionStatuses(original, null);
            assertEquals(false, hasStoredAccess(original));
        } finally {
            userRepository.deleteById(owner.getId());
        }
    }

    private boolean hasStoredAccess(String original) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT valid_until IS NOT NULL FROM app_store_subscription_link WHERE original_transaction_id = ?
            """, Boolean.class, original));
    }

    private void notifyApple(String payload, int expectedStatus) throws Exception {
        mockMvc.perform(post(AppStoreNotificationController.PATH).contentType("application/json")
            .content("{\"signedPayload\":\"" + payload + "\"}"))
            .andExpect(status().is(expectedStatus));
    }

    private void refresh(String path, int expectedStatus) throws Exception {
        mockMvc.perform(post(path).with(user(owner.getUsername())).with(csrf()))
            .andExpect(status().is(expectedStatus));
    }

    private void submit(User actor, String transaction, int expectedStatus) throws Exception {
        mockMvc.perform(post("/api/subscriptions/apple/transactions")
            .with(user(actor.getUsername())).with(csrf())
            .contentType("application/json")
            .content("{\"signedTransaction\":\"" + transaction + "\"}"))
            .andExpect(status().is(expectedStatus));
    }
}
