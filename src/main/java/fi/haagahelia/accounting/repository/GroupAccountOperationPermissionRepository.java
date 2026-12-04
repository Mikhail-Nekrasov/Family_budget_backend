package fi.haagahelia.accounting.repository;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import fi.haagahelia.accounting.model.User;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import fi.haagahelia.accounting.model.GroupAccountOperationPermission;

public interface GroupAccountOperationPermissionRepository
        extends JpaRepository<GroupAccountOperationPermission, Long> {
    @Query("SELECT p FROM GroupAccountOperationPermission p WHERE p.membership.id = :membershipId AND p.account.account_id = :accountId")
    Optional<GroupAccountOperationPermission> findPermission(@Param("membershipId") Long membershipId,
        @Param("accountId") Long accountId);
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM GroupAccountOperationPermission p WHERE p.membership.group.id = :groupId AND (p.membership.user = :user OR p.account.user = :user)")
    int deleteForDeparture(@Param("groupId") Long groupId, @Param("user") User user);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM GroupAccountOperationPermission p WHERE p.membership.group.id = :groupId AND p.account.account_id = :accountId")
    int deleteForSharedAccount(@Param("groupId") Long groupId, @Param("accountId") Long accountId);
}
