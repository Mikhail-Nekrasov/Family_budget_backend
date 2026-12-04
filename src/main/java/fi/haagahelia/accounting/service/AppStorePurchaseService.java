package fi.haagahelia.accounting.service;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.apple.itunes.storekit.model.InAppOwnershipType;
import com.apple.itunes.storekit.model.JWSTransactionDecodedPayload;
import com.apple.itunes.storekit.model.Type;
import com.apple.itunes.storekit.verification.SignedDataVerifier;
import com.apple.itunes.storekit.verification.VerificationException;
import com.apple.itunes.storekit.verification.VerificationStatus;

@Service
public class AppStorePurchaseService {
    private final JdbcTemplate jdbc;
    private final SignedDataVerifier verifier;
    private final String productId;

    public AppStorePurchaseService(JdbcTemplate jdbc, ObjectProvider<SignedDataVerifier> verifier,
            @Value("${budget.app-store.group-product-id:}") String productId) {
        this.jdbc = jdbc;
        this.verifier = verifier.getIfAvailable();
        this.productId = productId;
    }

    public void register(Long userId, String signedTransaction) {
        if (verifier == null || productId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App Store verification is unavailable");
        }
        if (signedTransaction == null || signedTransaction.isBlank() || signedTransaction.length() > 32768) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid signed transaction");
        }

        JWSTransactionDecodedPayload transaction;
        try {
            transaction = verifier.verifyAndDecodeTransaction(signedTransaction);
        } catch (VerificationException e) {
            if (e.getStatus() == VerificationStatus.RETRYABLE_VERIFICATION_FAILURE) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Try App Store verification again");
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid signed transaction");
        }

        String originalId = transaction.getOriginalTransactionId();
        if (!productId.equals(transaction.getProductId()) || originalId == null || !originalId.matches("[0-9]{1,32}")
                || transaction.getType() != Type.AUTO_RENEWABLE_SUBSCRIPTION
                || transaction.getInAppOwnershipType() != InAppOwnershipType.PURCHASED
                || transaction.getAppAccountToken() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported App Store transaction");
        }

        String environment = transaction.getEnvironment().name();
        int linked = jdbc.update("""
            INSERT INTO app_store_subscription_link (environment, original_transaction_id, user_id)
            SELECT ?, ?, user_id FROM app_store_account_token WHERE user_id = ? AND token = ?
            ON CONFLICT (environment, original_transaction_id) DO NOTHING
            """, environment, originalId, userId, transaction.getAppAccountToken());

        if (linked == 0 && !Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (
                SELECT 1 FROM app_store_subscription_link link
                JOIN app_store_account_token account ON account.user_id = link.user_id
                WHERE link.environment = ? AND link.original_transaction_id = ?
                  AND link.user_id = ? AND account.token = ?
            )
            """, Boolean.class, environment, originalId, userId, transaction.getAppAccountToken()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "App Store transaction belongs to a different account");
        }
    }
}
