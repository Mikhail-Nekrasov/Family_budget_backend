package fi.haagahelia.accounting.api;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.context.request.WebRequest;

import fi.haagahelia.accounting.api.dto.CreateGroupInvitationRequest;
import fi.haagahelia.accounting.api.dto.CreateGroupRequest;
import fi.haagahelia.accounting.api.dto.GroupInvitationResponse;
import fi.haagahelia.accounting.api.dto.GroupMemberResponse;
import fi.haagahelia.accounting.api.dto.GroupDisplayPreference;
import fi.haagahelia.accounting.api.dto.GroupBudgetSnapshot;
import fi.haagahelia.accounting.api.dto.GroupResponse;
import fi.haagahelia.accounting.api.dto.GroupSyncMembership;
import fi.haagahelia.accounting.api.dto.SetGroupMemberRoleRequest;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.GroupService;
import fi.haagahelia.accounting.service.GroupOrderService;
import fi.haagahelia.accounting.service.GroupOrderService.GroupOrder;
import fi.haagahelia.accounting.service.GroupBudgetSnapshotService;

@RestController
@RequestMapping("/api/groups")
public class GroupRestController {

    private final GroupService groupService;
    private final GroupOrderService orders;
    private final GroupBudgetSnapshotService snapshots;
    private final UserRepository userRepository;

    public GroupRestController(GroupService groupService,
                               UserRepository userRepository, GroupBudgetSnapshotService snapshots, GroupOrderService orders) {
        this.groupService = groupService;
        this.orders = orders;
        this.snapshots = snapshots;
        this.userRepository = userRepository;
    }

    private User getCurrentUser(Authentication auth) {
        User currentUser = userRepository.findByUsername(auth.getName());

        if (currentUser == null) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "User not found"
            );
        }

        return currentUser;
    }

    @PostMapping
    public ResponseEntity<GroupResponse> createGroup(
            @RequestBody CreateGroupRequest request,
            Authentication auth) {

        User currentUser = getCurrentUser(auth);

        if (currentUser == null) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "User not found"
            );
        }

        GroupResponse response = groupService.createGroup(
            request, currentUser
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/directory")
    public ResponseEntity<List<GroupService.DirectoryItem>> directory(Authentication auth) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(groupService.directory(getCurrentUser(auth)));
    }

    @GetMapping
    public List<GroupResponse> getGroups(Authentication auth) {
        User currentUser = getCurrentUser(auth);

        if (currentUser == null) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "User not found"
            );
        }

        return groupService.getGroups(currentUser);
    }

    @GetMapping("/order")
    public ResponseEntity<GroupOrder> order(Authentication auth) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(orders.list(getCurrentUser(auth).getId()));
    }

    @PutMapping("/order")
    public ResponseEntity<GroupOrder> saveOrder(Authentication auth, @RequestBody SaveGroupOrder request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(orders.save(getCurrentUser(auth).getId(), request.archived(), request.groupIds()));
    }

    public record SaveGroupOrder(boolean archived, List<Long> groupIds) {}

    @GetMapping("/{id}")
    public GroupResponse getGroup(
            @PathVariable("id") Long id,
            Authentication auth) {

        return groupService.getGroup(id, getCurrentUser(auth));
    }

    @PutMapping("/{id}")
    public GroupResponse updateGroup(@PathVariable Long id, @RequestBody CreateGroupRequest request, Authentication auth) {
        return groupService.updateGroup(id, request, getCurrentUser(auth));
    }

    public record Successor(Long userId) {}

    @GetMapping("/{id}/exit-options")
    public GroupService.ExitOptions exitOptions(@PathVariable Long id, Authentication auth) {
        return groupService.exitOptions(id, getCurrentUser(auth));
    }

    @GetMapping("/{id}/ownership-candidates")
    public List<GroupService.OwnershipCandidate> ownershipCandidates(@PathVariable Long id, Authentication auth) {
        return groupService.ownershipCandidates(id, getCurrentUser(auth));
    }

    @PostMapping("/{id}/assign-owner-and-leave")
    public ResponseEntity<Void> assignOwnerAndLeave(@PathVariable Long id, @RequestBody Successor successor, Authentication auth) {
        groupService.assignOwnershipAndLeave(id, successor.userId(), getCurrentUser(auth));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/sync-memberships")
    public ResponseEntity<List<GroupSyncMembership>> syncMemberships(Authentication auth) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(groupService.getSyncMemberships(getCurrentUser(auth)));
    }

    @GetMapping("/{id}/budget-snapshot")
    public ResponseEntity<GroupBudgetSnapshot> budgetSnapshot(
            @PathVariable Long id, Authentication auth, WebRequest request) {
        User actor = getCurrentUser(auth);
        GroupBudgetSnapshot snapshot = snapshots.get(id, actor);
        String etag = snapshots.validator(snapshot, actor);
        if (request.checkNotModified(etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(CacheControl.noStore()).eTag(etag).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(etag).body(snapshot);
    }

    @GetMapping("/{id}/display-preference")
    public GroupDisplayPreference getDisplayPreference(@PathVariable Long id, Authentication auth) {
        return groupService.getDisplayPreference(id, getCurrentUser(auth));
    }

    @PutMapping("/{id}/display-preference")
    public GroupDisplayPreference setDisplayPreference(@PathVariable Long id,
            @RequestBody GroupDisplayPreference preference, Authentication auth) {
        return groupService.setDisplayPreference(id, preference, getCurrentUser(auth));
    }

    @GetMapping("/{id}/members")
    public List<GroupMemberResponse> getMembers(
            @PathVariable("id") Long id,
            Authentication auth) {

        return groupService.getMembers(id, getCurrentUser(auth));
    }

    @PostMapping("/{id}/invitations")
    public ResponseEntity<GroupInvitationResponse> inviteUser(
            @PathVariable("id") Long id,
            @RequestBody CreateGroupInvitationRequest request,
            Authentication auth) {

        GroupInvitationResponse response = groupService.inviteUser(
            id, request.username(), getCurrentUser(auth)
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/{id}/leave")
    public ResponseEntity<Void> leaveGroup(
            @PathVariable("id") Long id,
            Authentication auth) {

        groupService.leaveGroup(id, getCurrentUser(auth));

        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{groupId}/members/{userId}/role")
    public ResponseEntity<Void> setMemberRole(
            @PathVariable("groupId") Long groupId,
            @PathVariable("userId") Long userId,
            @RequestBody SetGroupMemberRoleRequest request,
            Authentication auth) {

        groupService.setMemberRole(groupId, userId, request.role(), getCurrentUser(auth));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{groupId}/members/{userId}")
    public ResponseEntity<Void> removeMember(
            @PathVariable("groupId") Long groupId,
            @PathVariable("userId") Long userId,
            Authentication auth) {

        groupService.removeMember(
            groupId, userId, getCurrentUser(auth)
        );

        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteGroup(
            @PathVariable("id") Long id,
            Authentication auth) {

        groupService.deleteGroup(id, getCurrentUser(auth));

        return ResponseEntity.noContent().build();
    }
}