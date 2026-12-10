package fi.haagahelia.accounting.model;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(
    name = "group_membership",
    uniqueConstraints = @UniqueConstraint(
        name = "uq_group_membership",
        columnNames = {"group_id", "user_id"}
    )
)
@Getter
@NoArgsConstructor
public class GroupMembership {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "group_id", nullable = false)
    private BudgetGroup group;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "joined_at", nullable = false, updatable = false)
    private LocalDateTime joinedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "member_role", nullable = false, length = 16)
    private GroupMemberRole role = GroupMemberRole.MEMBER;

    @Column(name = "show_in_personal_budget", nullable = false)
    private boolean showInPersonalBudget;

    @Column(name = "selected_in_summary", nullable = false)
    private boolean selectedInSummary;

    public void setSelectedInSummary(boolean selectedInSummary) {
        this.selectedInSummary = selectedInSummary;
    }

    public void setShowInPersonalBudget(boolean showInPersonalBudget) {
        this.showInPersonalBudget = showInPersonalBudget;
    }

    public void setRole(GroupMemberRole role) {
        if (role == null) throw new IllegalArgumentException("Membership role is required");
        this.role = role;
    }

    public GroupMembership(BudgetGroup group, User user) {
        this.group = group;
        this.user = user;
        this.joinedAt = LocalDateTime.now(java.time.Clock.systemUTC());
    }
}