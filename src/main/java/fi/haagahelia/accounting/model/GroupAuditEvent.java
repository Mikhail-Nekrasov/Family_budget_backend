package fi.haagahelia.accounting.model;

import java.time.Instant;
import java.util.UUID;
import java.time.temporal.ChronoUnit;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;

@Entity
@Table(name = "group_audit_event")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class GroupAuditEvent {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "group_id", nullable = false, updatable = false)
    private BudgetGroup group;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "actor_id", nullable = false, updatable = false)
    private User actor;
    @Column(name = "actor_username", nullable = false, updatable = false)
    private String actorUsername;
    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;
    @Column(nullable = false, updatable = false)
    private String action;
    @Column(name = "entity_id", nullable = false, updatable = false)
    private Long entityId;
    @Column(name = "entity_sync_id", nullable = false, updatable = false)
    private UUID entitySyncId;
    @Column(name = "new_account_id", updatable = false)
    private Long newAccountId;
    @Column(name = "new_other_account_id", updatable = false)
    private Long newOtherAccountId;
    @Column(nullable = false, updatable = false)
    private boolean financial = true;
    @Column(name = "account_id", updatable = false)
    private Long accountId;
    @Column(name = "other_account_id", updatable = false)
    private Long otherAccountId;
    @Column(name = "before_state", columnDefinition = "text", updatable = false)
    private String beforeState;
    @Column(name = "after_state", columnDefinition = "text", updatable = false)
    private String afterState;

    public GroupAuditEvent(BudgetGroup group, User actor, String action, Long entityId, UUID entitySyncId,
            Long accountId, Long otherAccountId, Long newAccountId, Long newOtherAccountId, String beforeState, String afterState) {
        this(group, actor, action, entityId, entitySyncId, accountId, otherAccountId,
            newAccountId, newOtherAccountId, beforeState, afterState, true);
    }

    public GroupAuditEvent(BudgetGroup group, User actor, String action, Long entityId, UUID entitySyncId,
            Long accountId, Long otherAccountId, Long newAccountId, Long newOtherAccountId,
            String beforeState, String afterState, boolean financial) {
        this.financial = financial;
        this.group = group;
        this.actor = actor;
        this.actorUsername = actor.getUsername();
        this.occurredAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        this.action = action;
        this.entityId = entityId;
        this.entitySyncId = entitySyncId;
        this.newAccountId = newAccountId;
        this.newOtherAccountId = newOtherAccountId;
        this.accountId = accountId;
        this.otherAccountId = otherAccountId;
        this.beforeState = beforeState;
        this.afterState = afterState;
    }
}
