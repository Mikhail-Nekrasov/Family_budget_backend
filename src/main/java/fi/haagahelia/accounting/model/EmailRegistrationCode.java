package fi.haagahelia.accounting.model;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "email_registration_code")
@Getter
@NoArgsConstructor
public class EmailRegistrationCode {

    @Id
    @Column(length = 254)
    private String email;

    @Column(nullable = false)
    private UUID challengeId;

    @Column(nullable = false, length = 64)
    private String codeHash;

    @Column(nullable = false)
    private Instant issuedAt;

    @Column(nullable = false)
    private int attempts;

    private Instant verifiedAt;

    public void verify(String tokenHash, Instant now) {
        codeHash = tokenHash;
        verifiedAt = now;
    }

    public EmailRegistrationCode(String email) {
        this.email = email;
    }

    public void issue(UUID challengeId, String codeHash, Instant issuedAt) {
        this.challengeId = challengeId;
        this.codeHash = codeHash;
        this.issuedAt = issuedAt;
        this.attempts = 0;
        this.verifiedAt = null;
    }

    public void recordFailedAttempt() {
        attempts++;
    }
}
