package fi.haagahelia.accounting.model;

import java.time.LocalDateTime;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "budget_group")
@Getter
@NoArgsConstructor
public class BudgetGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false, length = 1000)
    private String description = "";

    @Column(nullable = false, length = 64)
    private String iconKey = "groups";

    @Column(length = 7)
    private String iconColor;

    public void setAppearance(String description, String iconKey, String iconColor) {
        this.description = description;
        this.iconKey = iconKey;
        this.iconColor = iconColor;
    }

    @Version
    private Long version;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private User owner;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "archived_at")
    private Instant archivedAt;

    @Column(name = "ownership_offer_id")
    private UUID ownershipOfferId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "ownership_recipient_id")
    private User ownershipRecipient;

    public void offerOwnership(User recipient) {
        ownershipOfferId = UUID.randomUUID();
        ownershipRecipient = recipient;
    }

    public void clearOwnershipOffer() {
        ownershipOfferId = null;
        ownershipRecipient = null;
    }

    public void acceptOwnership(User recipient) {
        owner = recipient;
        clearOwnershipOffer();
    }

    public void archive(Instant time) {
        clearOwnershipOffer();
        archivedAt = time;
    }

    public void restore() {
        archivedAt = null;
    }

    public BudgetGroup(String name, User owner) {
        this.name = name;
        this.owner = owner;
        this.createdAt = LocalDateTime.now(java.time.Clock.systemUTC());
    }

    public void setName(String name) {
        this.name = name;
    }
}