package fi.haagahelia.accounting.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import fi.haagahelia.accounting.api.dto.CurrencyAmount;
import fi.haagahelia.accounting.model.Account;
import fi.haagahelia.accounting.model.User;

public interface AccountRepository extends JpaRepository<Account, Long> {

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM Account a WHERE a.group.id = :groupId AND a.account_id = :accountId")
    int deleteOwnedGroupAccount(@Param("groupId") Long groupId, @Param("accountId") Long accountId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM Account a WHERE a.group.id = :groupId")
    int deleteOwnedGroupAccounts(@Param("groupId") Long groupId);

    @Query("SELECT a FROM Account a WHERE a.group.id = :groupId ORDER BY a.account_id")
    List<Account> findGroupAccounts(@Param("groupId") Long groupId);

    
    List<Account> findByName(String name);
    List<Account> findByUser(User user);

    @Query("""
        SELECT new fi.haagahelia.accounting.api.dto.CurrencyAmount(
            a.currencyCode,
            SUM(a.amount)
        )
        FROM Account a
        WHERE a.user = :user
        GROUP BY a.currencyCode
        ORDER BY a.currencyCode
        """)
    List<CurrencyAmount> sumBalancesByCurrency(
        @Param("user") User user
    );

    @Query("""
        SELECT COUNT(a) > 0
        FROM Account a
        WHERE a.syncId = :syncId
        """)
    boolean existsBySyncId(@Param("syncId") UUID syncId);

    @Query("""
        SELECT a
        FROM Account a
        WHERE a.syncId = :syncId AND a.user = :user
        """)
    Optional<Account> findOwnedBySyncId(
        @Param("syncId") UUID syncId,
        @Param("user") User user
    );
    Optional<Account> findBySyncId(UUID syncId);
}
