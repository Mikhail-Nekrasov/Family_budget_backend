package fi.haagahelia.accounting.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import fi.haagahelia.accounting.model.GroupMembership;
import fi.haagahelia.accounting.model.User;

public interface GroupMembershipRepository extends JpaRepository<GroupMembership, Long> {

    interface DirectoryMember {
        Long getGroupId();
        Long getUserId();
        String getUsername();
        fi.haagahelia.accounting.model.GroupMemberRole getMemberRole();
        java.time.LocalDateTime getJoinedAt();
    }

    @Query("""
        SELECT m.group.id AS groupId, m.user.id AS userId, m.user.username AS username,
               m.role AS memberRole, m.joinedAt AS joinedAt
        FROM GroupMembership m
        WHERE m.group.id IN :ids ORDER BY m.group.id, m.joinedAt, m.id
        """)
    List<DirectoryMember> directoryMembers(@Param("ids") List<Long> ids);

    long countByGroup_Id(Long groupId);

    @Query("""
        SELECT m FROM GroupMembership m
        JOIN FETCH m.group g
        WHERE m.user = :user
        ORDER BY g.createdAt DESC, g.id DESC
        """)
    List<GroupMembership> findSyncMemberships(@Param("user") User user);

    Optional<GroupMembership> findByGroup_IdAndUser(Long groupId, User user);

    Optional<GroupMembership> findByGroup_IdAndUser_Id(Long groupId, Long userId);

    boolean existsByGroup_IdAndUser(Long groupId, User user);

    List<GroupMembership> findByGroup_IdOrderByJoinedAtAscIdAsc(Long groupId);

    long deleteByGroup_IdAndUser(Long groupId, User user);
}