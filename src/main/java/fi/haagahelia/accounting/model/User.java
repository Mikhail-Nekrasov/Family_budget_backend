package fi.haagahelia.accounting.model;

import java.util.HashSet;
import java.util.Set;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Entity
@Getter
@Setter
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true)
    private String username;
    private String password;
    private java.time.Instant registeredAt = java.time.Instant.now();
    private long securityVersion;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name="apple_subject", unique=true)
    private String appleSubject;
    @Column(name="preferred_language",length=2)
    private String preferredLanguage;
    @Column(name="apple_revoked_at_ms", nullable=false)
    private long appleRevokedAtMs;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name="apple_only", nullable=false)
    private boolean appleOnly;

    @Column(name = "verified_email", unique = true, length = 254)
    private String verifiedEmail;

    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(
        name = "users_roles",
        joinColumns = @JoinColumn(name = "user_id"),
        inverseJoinColumns = @JoinColumn(name = "role_id")
    )
    private Set<Role> roles;

    public User() {}

    public User(String username, String password, Role role) {
        this.username = username;
        this.password = password;
        this.roles = new HashSet<>();
        this.roles.add(role);
    }

}
