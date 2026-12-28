package fi.haagahelia.accounting.service;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.GroupDisplayPreference;
import fi.haagahelia.accounting.api.dto.CreateGroupRequest;
import fi.haagahelia.accounting.api.dto.GroupResponse;
import fi.haagahelia.accounting.api.dto.GroupSyncMembership;
import fi.haagahelia.accounting.api.dto.GroupInvitationResponse;
import fi.haagahelia.accounting.api.dto.GroupMemberResponse;
import fi.haagahelia.accounting.model.BudgetGroup;
import fi.haagahelia.accounting.model.GroupInvitation;
import fi.haagahelia.accounting.model.GroupMembership;
import fi.haagahelia.accounting.model.GroupMemberRole;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.BudgetGroupRepository;
import fi.haagahelia.accounting.repository.GroupAccountAccessRepository;
import fi.haagahelia.accounting.repository.GroupInvitationRepository;
import fi.haagahelia.accounting.repository.GroupMembershipRepository;
import fi.haagahelia.accounting.repository.GroupAccountOperationPermissionRepository;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.repository.GroupAuditEventRepository;
import fi.haagahelia.accounting.repository.AccountRepository;
import fi.haagahelia.accounting.repository.EntryRepository;
import fi.haagahelia.accounting.repository.TransferRepository;

@Service
public class GroupService {
    private final GroupSubscriptionPolicy subscription;
    private final JdbcTemplate inviteDb;

    private final GroupAuditEventRepository financialJournal;
    private final PersonalShareService personalShares;
    private final AccountRepository ownedAccounts;
    private final EntryRepository groupEntries;
    private final TransferRepository groupTransfers;
    private final BudgetGroupRepository groupRepository;
    private final GroupCategoryTemplateService categoryTemplates;
    private final GroupAccountOperationPermissionRepository operationPermissions;
    private final GroupMembershipRepository membershipRepository;
    private final GroupInvitationRepository invitationRepository;
    private final UserRepository userRepository;
    private final GroupAccountAccessRepository accountAccessRepository;

    public GroupService(BudgetGroupRepository groupRepository,
                        GroupMembershipRepository membershipRepository,
                        GroupInvitationRepository invitationRepository,
                        UserRepository userRepository,
                        GroupAccountAccessRepository accountAccessRepository,
                        GroupCategoryTemplateService categoryTemplates,
                        GroupAccountOperationPermissionRepository operationPermissions,
                        GroupAuditEventRepository financialJournal, AccountRepository ownedAccounts,
                        EntryRepository groupEntries, TransferRepository groupTransfers, PersonalShareService personalShares,
                        GroupSubscriptionPolicy subscription, JdbcTemplate inviteDb) {
        this.inviteDb = inviteDb;
        this.subscription = subscription;
        this.groupRepository = groupRepository;
        this.membershipRepository = membershipRepository;
        this.invitationRepository = invitationRepository;
        this.userRepository = userRepository;
        this.accountAccessRepository = accountAccessRepository;
        this.categoryTemplates = categoryTemplates;
        this.operationPermissions = operationPermissions;
        this.financialJournal = financialJournal;
        this.personalShares = personalShares;
        this.ownedAccounts = ownedAccounts;
        this.groupEntries = groupEntries;
        this.groupTransfers = groupTransfers;
    }

    @Transactional
    public GroupResponse createGroup(String name, User currentUser) {
        return createGroup(new CreateGroupRequest(name, null, null, null, false), currentUser);
    }

    @Transactional
    public GroupResponse createGroup(CreateGroupRequest request, User currentUser) {
        var details = validateDetails(request);
        subscription.requireSubscription(currentUser.getId());
        BudgetGroup group = new BudgetGroup(details.name(), currentUser);
        group.setAppearance(details.description(), details.iconKey(), details.iconColor());
        groupRepository.save(group);

        GroupMembership membership = new GroupMembership(group, currentUser);
        membership.setShowInPersonalBudget(Boolean.TRUE.equals(request.showInPersonalBudget()));
        membershipRepository.save(membership);
        categoryTemplates.createForNewGroup(group);

        return subscription.response(group);
    }

    @Transactional
    public GroupResponse updateGroup(Long groupId, CreateGroupRequest request, User actor) {
        BudgetGroup group = lockGroup(groupId);
        GroupMembership membership = requireMember(group, actor);
        if (!isOwner(group, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the group owner can edit the group");
        }
        subscription.requireWritable(group);
        var details = validateDetails(request);
        group.setName(details.name());
        group.setAppearance(details.description(), details.iconKey(), details.iconColor());
        if (request.showInPersonalBudget() != null) {
            membership.setShowInPersonalBudget(request.showInPersonalBudget());
        }
        return subscription.response(group);
    }

    private record GroupDetails(String name, String description, String iconKey, String iconColor) {}

    private GroupDetails validateDetails(CreateGroupRequest request) {
        String name = request.name();
        if (name == null || name.isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Group name is required"
            );
        }

        String normalizedName = name.strip();

        if (normalizedName.length() > 100) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Group name must not exceed 100 characters"
            );
        }

        String description = request.description() == null ? "" : request.description().strip();
        String iconKey = request.iconKey() == null ? "groups" : request.iconKey();
        String iconColor = request.iconColor();
        if (description.length() > 1000 || !iconKey.matches("[a-zA-Z0-9_-]{1,64}")
                || (iconColor != null && !iconColor.matches("#[0-9A-Fa-f]{6}"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid group appearance");
        }

        return new GroupDetails(normalizedName, description, iconKey, iconColor);
    }

    public record DirectoryItem(GroupResponse group, List<GroupMemberResponse> members) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<DirectoryItem> directory(User actor) {
        var groups = groupRepository.findGroupsByMember(actor);
        if (groups.isEmpty()) return List.of();
        var owners = groups.stream().map(g -> g.getOwner().getId()).collect(java.util.stream.Collectors.toSet());
        var active = subscription.activeOwners(owners);
        var ids = groups.stream().map(g -> g.getId()).toList();
        var rows = membershipRepository.directoryMembers(ids).stream()
            .collect(java.util.stream.Collectors.groupingBy(m -> m.getGroupId()));
        return groups.stream().map(group -> {
            Long owner = group.getOwner().getId();
            var members = rows.getOrDefault(group.getId(), List.of()).stream()
                .map(m -> new GroupMemberResponse(m.getUserId(), m.getUsername(), owner.equals(m.getUserId()),
                    m.getMemberRole(), m.getJoinedAt().toInstant(java.time.ZoneOffset.UTC))).toList();
            return new DirectoryItem(subscription.response(group, active.contains(owner)), members);
        }).toList();
    }

    @Transactional(readOnly = true)
    public List<GroupResponse> getGroups(User currentUser) {
        return groupRepository.findGroupsByMember(currentUser)
            .stream()
            .map(subscription::response)
            .toList();
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<GroupSyncMembership> getSyncMemberships(User user) {
        return membershipRepository.findSyncMemberships(user).stream()
            .map(membership -> new GroupSyncMembership(subscription.response(membership.getGroup()),
                membership.getGroup().getArchivedAt()==null && membership.isShowInPersonalBudget(),
                membership.getGroup().getArchivedAt()==null && membership.isSelectedInSummary()))
            .toList();
    }

    private BudgetGroup requireMembership(Long groupId, User currentUser) {
        BudgetGroup group = groupRepository.findById(groupId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Group not found"
            ));

        if (!membershipRepository.existsByGroup_IdAndUser(groupId, currentUser)) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Group access denied"
            );
        }

        return group;
    }

    @Transactional(readOnly = true)
    public GroupDisplayPreference getDisplayPreference(Long groupId, User actor) {
        BudgetGroup group = requireMembership(groupId, actor);
        GroupMembership membership = requireMember(group, actor);
        if (group.getArchivedAt()!=null) return new GroupDisplayPreference(false,false);
        return new GroupDisplayPreference(membership.isShowInPersonalBudget(), membership.isSelectedInSummary());
    }

    @Transactional
    public GroupDisplayPreference setDisplayPreference(Long groupId, GroupDisplayPreference preference, User actor) {
        BudgetGroup group = lockGroup(groupId);
        GroupMembership membership = requireMember(group, actor);
        GroupLifecycleService.requireActive(group);
        if (preference.showInPersonalBudget() == null && preference.selectedInSummary() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A display preference is required");
        }
        if (preference.showInPersonalBudget() != null) {
            membership.setShowInPersonalBudget(preference.showInPersonalBudget());
        }
        if (preference.selectedInSummary() != null) {
            if (preference.selectedInSummary() && !membership.isShowInPersonalBudget()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "The group is unavailable for the summary");
            }
            membership.setSelectedInSummary(preference.selectedInSummary());
        }
        return new GroupDisplayPreference(membership.isShowInPersonalBudget(), membership.isSelectedInSummary());
    }

    private BudgetGroup lockGroup(Long groupId) {
        return groupRepository.findByIdForUpdate(groupId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found"));
    }

    private GroupMembership requireMember(BudgetGroup group, User user) {
        return membershipRepository.findByGroup_IdAndUser(group.getId(), user)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Group access denied"));
    }

    private boolean isOwner(BudgetGroup group, User user) {
        return group.getOwner().getId().equals(user.getId());
    }

    private void requireManager(BudgetGroup group, User user) {
        GroupMembership membership = requireMember(group, user);
        if (!isOwner(group, user) && membership.getRole() != GroupMemberRole.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Group management access denied");
        }
    }

    @Transactional
    public void setMemberRole(Long groupId, Long userId, GroupMemberRole role, User currentUser) {
        BudgetGroup group = lockGroup(groupId);
        GroupLifecycleService.requireActive(group);
        requireMember(group, currentUser);
        if (!isOwner(group, currentUser)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the group owner can change member roles");
        }
        if (role == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Member role is required");
        }
        if (group.getOwner().getId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The group owner's role cannot be changed");
        }
        User target = userRepository.findById(userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        GroupMembership membership = membershipRepository.findByGroup_IdAndUser(groupId, target)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group member not found"));
        if (role == GroupMemberRole.ADMIN && membership.getRole() != GroupMemberRole.ADMIN) {
            subscription.requireSubscription(group.getOwner().getId());
        }
        membership.setRole(role);
    }

    @Transactional(readOnly = true)
    public GroupResponse getGroup(Long groupId, User currentUser) {
        BudgetGroup group = requireMembership(groupId, currentUser);

        return subscription.response(group);
    }

    @Transactional(readOnly = true)
    public List<GroupMemberResponse> getMembers(
            Long groupId, User currentUser) {

        BudgetGroup group = requireMembership(groupId, currentUser);
        Long ownerId = group.getOwner().getId();

        return membershipRepository
            .findByGroup_IdOrderByJoinedAtAscIdAsc(groupId)
            .stream()
            .map(membership -> new GroupMemberResponse(
                membership.getUser().getId(),
                membership.getUser().getUsername(),
                ownerId.equals(membership.getUser().getId()),
                membership.getRole(),
                membership.getJoinedAt().toInstant(java.time.ZoneOffset.UTC)
            ))
            .toList();
    }

    @Transactional
    public GroupInvitationResponse inviteUser(
            Long groupId, String username, User currentUser) {

        BudgetGroup group = lockGroup(groupId);
        GroupLifecycleService.requireActive(group);
        requireManager(group, currentUser);
        subscription.requireSubscription(group.getOwner().getId());

        if (username == null || username.isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Username is required"
            );
        }

        User recipient = userRepository.findByUsername(username);

        if (recipient == null) {
            throw new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "User not found"
            );
        }

        if (membershipRepository.existsByGroup_IdAndUser(groupId, recipient)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "User is already a group member"
            );
        }

        if (invitationRepository.existsByGroup_IdAndInvitedUser(
                groupId, recipient)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "User already has an invitation to this group"
            );
        }

        GroupInvitation invitation = invitationRepository.save(
            new GroupInvitation(group, recipient, currentUser)
        );

        return invitationResponse(invitation);
    }

    @Transactional(readOnly = true)
    public List<GroupInvitationResponse> getInvitations(User currentUser) {
        return invitationRepository.findByInvitedUserOrderByCreatedAtDescIdDesc(currentUser)
            .stream().map(this::invitationResponse).toList();
    }

    private GroupInvitationResponse invitationResponse(GroupInvitation invitation) {
        var group = invitation.getGroup();
        return new GroupInvitationResponse(invitation.getId(), group.getId(), group.getName(),
            invitation.getInvitedUser().getUsername(), invitation.getInvitedBy().getUsername(),
            invitation.getCreatedAt(), group.getDescription(), membershipRepository.countByGroup_Id(group.getId()),
            group.getIconKey(), group.getIconColor(),
            GroupInvitationResponse.avatarIndex(invitation.getInvitedBy().getId()));
    }

    private GroupInvitation requireInvitationRecipient(
            Long invitationId, User currentUser) {

        GroupInvitation reference = invitationRepository.findById(invitationId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Invitation not found"));
        if (!reference.getInvitedUser().getId().equals(currentUser.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invitation access denied");
        }
        lockGroup(reference.getGroup().getId());

        GroupInvitation invitation = invitationRepository
            .findByIdForUpdate(invitationId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Invitation not found"
            ));

        if (!invitation.getInvitedUser().getId().equals(currentUser.getId())) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Invitation access denied"
            );
        }

        return invitation;
    }

    @Transactional
    public GroupResponse acceptInvitation(
            Long invitationId, User currentUser) {

        GroupInvitation invitation = requireInvitationRecipient(
            invitationId, currentUser
        );

        BudgetGroup group = invitation.getGroup();
        subscription.requireWritable(group);

        if (!membershipRepository.existsByGroup_IdAndUser(
                group.getId(), currentUser)) {
            membershipRepository.save(
                new GroupMembership(group, currentUser)
            );
        }

        invitationRepository.delete(invitation);

        return subscription.response(group);
    }

    @Transactional
    public void declineInvitation(
            Long invitationId, User currentUser) {

        GroupInvitation invitation = requireInvitationRecipient(
            invitationId, currentUser
        );

        invitationRepository.delete(invitation);
    }

    private void removeMembership(BudgetGroup group, User user) {
        Long groupId = group.getId();
        if (group.getOwnershipRecipient() != null && user.getId().equals(group.getOwnershipRecipient().getId())) {
            group.clearOwnershipOffer();
            groupRepository.flush();
        }
        operationPermissions.deleteForDeparture(groupId, user);
        accountAccessRepository.deleteSharedAccountsOfUser(groupId, user);
        membershipRepository.deleteByGroup_IdAndUser(groupId, user);
    }

    public record OwnershipCandidate(Long userId, String username, boolean eligible) {}

    @Transactional(readOnly = true)
    public List<OwnershipCandidate> ownershipCandidates(Long groupId, User actor) {
        BudgetGroup group = requireMembership(groupId, actor);
        requireGroupOwner(group, actor);
        return membershipRepository.findByGroup_IdOrderByJoinedAtAscIdAsc(groupId).stream()
            .filter(member -> !member.getUser().getId().equals(actor.getId()))
            .map(member -> new OwnershipCandidate(member.getUser().getId(), member.getUser().getUsername(),
                subscription.access(member.getUser().getId()).canCreateGroups()))
            .toList();
    }

    private void requireGroupOwner(BudgetGroup group, User actor) {
        if (!isOwner(group, actor)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the owner can assign ownership");
    }

    @Transactional
    public void assignOwnershipAndLeave(Long groupId, Long successorId, User actor) {
        BudgetGroup group = lockGroup(groupId);
        requireMember(group, actor);
        requireGroupOwner(group, actor);
        if (successorId == null || successorId.equals(actor.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose another current group member");
        }
        GroupMembership successor = membershipRepository.findByGroup_IdAndUser_Id(groupId, successorId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group member not found"));
        subscription.requireSubscription(successorId);
        successor.setRole(GroupMemberRole.MEMBER);
        inviteDb.update("delete from group_invite_link where group_id=?", groupId);
        group.acceptOwnership(successor.getUser());
        groupRepository.flush();
        removeMembership(group, actor);
    }

    @Transactional
    public void leaveGroup(Long groupId, User currentUser) {
        BudgetGroup group = lockGroup(groupId);
        requireMember(group, currentUser);

        if (group.getOwner().getId().equals(currentUser.getId())) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "The group owner cannot leave the group"
            );
        }

        removeMembership(group, currentUser);
    }

    @Transactional
    public void removeMember(
            Long groupId, Long userId, User currentUser) {

        BudgetGroup group = lockGroup(groupId);
        GroupLifecycleService.requireActive(group);
        requireManager(group, currentUser);

        if (group.getOwner().getId().equals(userId)) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "The group owner cannot be removed"
            );
        }

        User member = userRepository.findById(userId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "User not found"
            ));

        GroupMembership membership = membershipRepository.findByGroup_IdAndUser(groupId, member)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group member not found"));
        if (!isOwner(group, currentUser) && membership.getRole() == GroupMemberRole.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the group owner can remove administrators");
        }

        removeMembership(group, member);
    }

    public record ExitOptions(List<OwnershipCandidate> candidates, boolean canDelete) {}

    @Transactional(readOnly = true)
    public ExitOptions exitOptions(Long groupId, User actor) {
        var candidates = ownershipCandidates(groupId, actor);
        return new ExitOptions(candidates, deletionBlock(groupId) == null);
    }

    private String deletionBlock(Long groupId) {
        if (financialJournal.existsByGroup_IdAndFinancialTrue(groupId) || personalShares.hasHistory(groupId)) {
            return "A group with financial history cannot be deleted";
        }
        var accounts = ownedAccounts.findGroupAccounts(groupId);
        for (var account : accounts) {
            if (groupEntries.existsByAccount(account) || groupTransfers.accountHasTransfers(account.getAccount_id())) {
                return "A group with operations cannot be deleted";
            }
        }
        return null;
    }

    @Transactional
    public void deleteGroup(Long groupId, User currentUser) {
        BudgetGroup group = lockGroup(groupId);
        requireMember(group, currentUser);

        if (!group.getOwner().getId().equals(currentUser.getId())) {
            throw new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only the group owner can delete the group"
            );
        }

        String reason = deletionBlock(groupId);
        if (reason != null) throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
        ownedAccounts.deleteOwnedGroupAccounts(groupId);
        groupRepository.deleteGroupById(groupId);
    }
}