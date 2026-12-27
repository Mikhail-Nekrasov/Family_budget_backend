package fi.haagahelia.accounting.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.GroupResponse;
import fi.haagahelia.accounting.model.BudgetGroup;
import fi.haagahelia.accounting.model.GroupMemberRole;
import fi.haagahelia.accounting.model.GroupMembership;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.BudgetGroupRepository;
import fi.haagahelia.accounting.repository.GroupMembershipRepository;

@Service
public class GroupLifecycleService {
    private final GroupSubscriptionPolicy subscription;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final JdbcTemplate jdbc;

    public GroupLifecycleService(BudgetGroupRepository groups, GroupMembershipRepository members, JdbcTemplate jdbc, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.groups = groups;
        this.members = members;
        this.jdbc = jdbc;
    }

    public record OwnershipOffer(UUID id, Long ownerId, Long recipientId) {}

    static void requireActive(BudgetGroup group) {
        if (group.getArchivedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The group is archived");
        }
    }

    private BudgetGroup group(Long id, User actor, boolean lock) {
        BudgetGroup group = (lock ? groups.findByIdForUpdate(id) : groups.findById(id))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));
        member(id, actor.getId());
        return group;
    }

    private GroupMembership member(Long groupId, Long userId) {
        return members.findByGroup_IdAndUser_Id(groupId, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Group membership is required"));
    }

    private void requireOwner(BudgetGroup group, User actor) {
        if (!group.getOwner().getId().equals(actor.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the group owner can perform this action");
        }
    }

    private OwnershipOffer currentOffer(BudgetGroup group) {
        if (group.getOwnershipOfferId() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ownership offer not found");
        }
        return new OwnershipOffer(group.getOwnershipOfferId(), group.getOwner().getId(), group.getOwnershipRecipient().getId());
    }

    @Transactional(readOnly = true)
    public OwnershipOffer offer(Long groupId, User actor) {
        BudgetGroup group = group(groupId, actor, false);
        OwnershipOffer offer = currentOffer(group);
        if (!offer.ownerId().equals(actor.getId()) && !offer.recipientId().equals(actor.getId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ownership offer not found");
        }
        return offer;
    }

    @Transactional
    public OwnershipOffer propose(Long groupId, Long recipientId, User actor) {
        BudgetGroup group = group(groupId, actor, true);
        requireOwner(group, actor);
        requireActive(group);
        if (recipientId == null || actor.getId().equals(recipientId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose another current group member");
        }
        GroupMembership recipient = member(groupId, recipientId);
        if (group.getOwnershipOfferId() != null) {
            OwnershipOffer pending = currentOffer(group);
            if (pending.recipientId().equals(recipientId)) return pending;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Cancel the pending ownership offer first");
        }
        group.offerOwnership(recipient.getUser());
        return currentOffer(group);
    }

    @Transactional
    public GroupResponse accept(Long groupId, UUID offerId, User actor) {
        BudgetGroup group = group(groupId, actor, true);
        requireActive(group);
        OwnershipOffer offer = currentOffer(group);
        if (!offer.id().equals(offerId) || !offer.recipientId().equals(actor.getId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ownership offer not found");
        }
        member(groupId, offer.ownerId()).setRole(GroupMemberRole.MEMBER);
        member(groupId, offer.recipientId()).setRole(GroupMemberRole.MEMBER);
        jdbc.update("delete from group_invite_link where group_id=?",groupId);
        group.acceptOwnership(actor);
        return subscription.response(group);
    }

    @Transactional
    public void cancel(Long groupId, UUID offerId, User actor) {
        BudgetGroup group = group(groupId, actor, true);
        OwnershipOffer offer = currentOffer(group);
        if (!offer.id().equals(offerId) || !(offer.ownerId().equals(actor.getId()) || offer.recipientId().equals(actor.getId()))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ownership offer not found");
        }
        group.clearOwnershipOffer();
    }

    @Transactional
    public GroupResponse setArchived(Long groupId, boolean archived, User actor) {
        BudgetGroup group = group(groupId, actor, true);
        requireOwner(group, actor);
        if (archived && group.getArchivedAt() == null) {
        jdbc.update("delete from group_invite_link where group_id=?",groupId);
            group.archive(Instant.now().truncatedTo(ChronoUnit.MICROS));
            jdbc.update("""
                UPDATE personal_share SET active = FALSE, version = version + 1
                WHERE group_id = ? AND active
                """, groupId);
            jdbc.update("""
                UPDATE personal_share_period period SET closed_at = ?
                FROM personal_share share
                WHERE period.share_id = share.id AND share.group_id = ? AND period.closed_at IS NULL
                """, java.time.OffsetDateTime.ofInstant(group.getArchivedAt(), java.time.ZoneOffset.UTC), groupId);
        } else if (!archived && group.getArchivedAt() != null) {
            group.restore();
            jdbc.update("""
                WITH resumed AS (
                    UPDATE personal_share share
                    SET active = TRUE, version = share.version + 1,
                        account_name = account.name, currency_code = account.currency_code, icon_key = account.icon_key
                    FROM group_account_access grant_row JOIN account ON account.account_id = grant_row.account_id
                    WHERE grant_row.group_id = ? AND share.group_id = grant_row.group_id
                        AND share.source_account_id = account.account_id AND account.archived_at IS NULL AND NOT share.active
                        AND EXISTS (SELECT 1 FROM group_membership membership
                            WHERE membership.group_id = share.group_id AND membership.user_id = share.owner_id)
                    RETURNING share.id
                )
                INSERT INTO personal_share_period (share_id, opened_at)
                SELECT id, statement_timestamp() FROM resumed
                """, groupId);
        }
        return subscription.response(group);
    }
}
