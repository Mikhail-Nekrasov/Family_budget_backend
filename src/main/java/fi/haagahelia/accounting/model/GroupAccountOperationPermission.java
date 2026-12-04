package fi.haagahelia.accounting.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "group_account_operation_permission", uniqueConstraints =
    @UniqueConstraint(columnNames = {"membership_id", "account_id"}))
@Getter
@NoArgsConstructor
public class GroupAccountOperationPermission {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "membership_id", nullable = false, updatable = false)
    private GroupMembership membership;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "account_id", nullable = false, updatable = false)
    private Account account;
    @Column(name = "own_operations", nullable = false)
    private boolean ownOperations;
    @Column(name = "other_operations", nullable = false)
    private boolean otherOperations;
    @Version
    private Long version;

    public GroupAccountOperationPermission(GroupMembership membership, Account account,
            boolean ownOperations, boolean otherOperations) {
        this.membership = membership;
        this.account = account;
        setPermissions(ownOperations, otherOperations);
    }

    public void setPermissions(boolean ownOperations, boolean otherOperations) {
        this.ownOperations = ownOperations;
        this.otherOperations = otherOperations;
    }
}
