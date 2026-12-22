package fi.haagahelia.accounting.model;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "mobile_refresh_token")
public class MobileRefreshToken {

    @Id
    @Column(length = 64)
    private String tokenHash;

    @Column(nullable = false)
    private Long userId;
    @lombok.Setter @lombok.Getter @Column(name="apple_login_ms")
    private Long appleLoginMs;

    @Column(nullable = false)
    private Instant expiresAt;
    @lombok.Setter @Column(name = "installation_hash", length = 64) private String installationHash;
    @lombok.Getter private java.util.UUID deviceId = java.util.UUID.randomUUID();
    @lombok.Getter @lombok.Setter private String deviceName = "Mobile";
    @lombok.Getter private Instant lastSeen = Instant.now();
    public void touch(Instant now) { lastSeen = now; expiresAt = now.plus(java.time.Duration.ofDays(30)); }

    protected MobileRefreshToken() {
    }

    public MobileRefreshToken(String tokenHash, Long userId, Instant expiresAt) {
        this.tokenHash = tokenHash;
        this.userId = userId;
        this.expiresAt = expiresAt;
    }

    public Long getUserId() {
        return userId;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }
}
