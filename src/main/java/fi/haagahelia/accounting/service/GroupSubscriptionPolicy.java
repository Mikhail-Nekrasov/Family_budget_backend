package fi.haagahelia.accounting.service;

import java.time.OffsetDateTime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.apple.itunes.storekit.model.Environment;

import fi.haagahelia.accounting.api.dto.GroupResponse;
import fi.haagahelia.accounting.api.dto.GroupSubscriptionAccess;
import fi.haagahelia.accounting.model.BudgetGroup;

@Service
public class GroupSubscriptionPolicy {
    private final JdbcTemplate jdbc;
    private final boolean enforced;
    private final String appleEnvironment;

    public GroupSubscriptionPolicy(JdbcTemplate jdbc,
            @Value("${budget.groups.subscription-enforced:true}") boolean enforced,
            @Value("${budget.app-store.environment:PRODUCTION}") Environment appleEnvironment) {
        this.jdbc = jdbc;
        this.enforced = enforced;
        this.appleEnvironment = appleEnvironment.name();
    }

    public GroupSubscriptionAccess access(Long userId) {
        return jdbc.queryForObject("""
            SELECT valid_until, COALESCE(valid_until > statement_timestamp(), FALSE) AS active
            FROM (
                SELECT MAX(valid_until) AS valid_until
                FROM (
                    SELECT valid_until FROM group_subscription_entitlement WHERE user_id = ?
                    UNION ALL
                    SELECT valid_until FROM app_store_subscription_link WHERE user_id = ? AND environment = ?
                ) AS entitlements
            ) AS latest
            """, (rs, row) -> new GroupSubscriptionAccess(enforced, !enforced || rs.getBoolean("active"),
                rs.getObject("valid_until", OffsetDateTime.class)), userId, userId, appleEnvironment);
    }

    private boolean hasSubscription(Long ownerId) {
        return !enforced || access(ownerId).canCreateGroups();
    }

    void requireSubscription(Long ownerId) {
        if (!hasSubscription(ownerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The group owner needs an active subscription");
        }
    }

    void requireWritable(BudgetGroup group) {
        GroupLifecycleService.requireActive(group);
        requireSubscription(group.getOwner().getId());
    }

    java.util.Set<Long> activeOwners(java.util.Set<Long> ids) {
        if (!enforced || ids.isEmpty()) return ids;
        var query = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc);
        return new java.util.HashSet<>(query.queryForList("""
            SELECT user_id FROM group_subscription_entitlement
            WHERE user_id IN (:ids) AND valid_until > statement_timestamp()
            UNION
            SELECT user_id FROM app_store_subscription_link
            WHERE user_id IN (:ids) AND environment = :environment AND valid_until > statement_timestamp()
            """, java.util.Map.of("ids", ids, "environment", appleEnvironment), Long.class));
    }

    GroupResponse response(BudgetGroup group) {
        return response(group, group.getArchivedAt() == null && hasSubscription(group.getOwner().getId()));
    }

    GroupResponse response(BudgetGroup group, boolean subscribed) {
        GroupResponse.Mode mode = GroupResponse.Mode.ARCHIVED;
        if (group.getArchivedAt() == null) {
            mode = subscribed ? GroupResponse.Mode.ACTIVE : GroupResponse.Mode.READ_ONLY;
        }
        return new GroupResponse(group.getId(), group.getName(), group.getOwner().getId(),
            group.getCreatedAt().toInstant(java.time.ZoneOffset.UTC), group.getArchivedAt(), mode,
            group.getDescription(), group.getIconKey(), group.getIconColor());
    }
}
