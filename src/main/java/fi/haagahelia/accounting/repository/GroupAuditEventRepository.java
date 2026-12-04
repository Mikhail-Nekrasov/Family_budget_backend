package fi.haagahelia.accounting.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import fi.haagahelia.accounting.model.GroupAuditEvent;

public interface GroupAuditEventRepository extends JpaRepository<GroupAuditEvent, Long> {
    java.util.Optional<GroupAuditEvent> findFirstByGroup_IdAndActionAndEntityIdOrderByIdDesc(Long groupId, String action, Long entityId);
    boolean existsByEntitySyncId(java.util.UUID syncId);
    boolean existsByGroup_Id(Long groupId);
    boolean existsByGroup_IdAndFinancialTrue(Long groupId);
    Page<GroupAuditEvent> findByGroup_IdAndFinancialOrderByIdDesc(Long groupId, boolean financial, Pageable pageable);
    Page<GroupAuditEvent> findByGroup_IdOrderByIdDesc(Long groupId, Pageable pageable);
    @Query("SELECT count(e) > 0 FROM GroupAuditEvent e WHERE e.financial = true AND e.group.id = :groupId AND (e.accountId = :accountId OR e.otherAccountId = :accountId OR e.newAccountId = :accountId OR e.newOtherAccountId = :accountId)")
    boolean accountHasHistory(@Param("groupId") Long groupId, @Param("accountId") Long accountId);
}
