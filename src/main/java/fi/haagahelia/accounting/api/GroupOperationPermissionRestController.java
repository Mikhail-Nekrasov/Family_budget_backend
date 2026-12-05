package fi.haagahelia.accounting.api;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.UserRepository;
import fi.haagahelia.accounting.service.GroupOperationPermissionService;

@RestController
@RequestMapping("/api/groups/{groupId}/accounts/{accountId}/operation-permissions")
public class GroupOperationPermissionRestController {
    private final GroupOperationPermissionService permissions;
    private final UserRepository users;

    public GroupOperationPermissionRestController(GroupOperationPermissionService permissions, UserRepository users) {
        this.permissions = permissions;
        this.users = users;
    }

    private User currentUser(Authentication auth) {
        User user = users.findByUsername(auth.getName());
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found");
        return user;
    }

    @GetMapping
    public List<GroupOperationPermissionResponse> getPermissions(@PathVariable Long groupId,
            @PathVariable Long accountId, Authentication auth) {
        return permissions.getPermissions(groupId, accountId, currentUser(auth));
    }

    @GetMapping("/me")
    public GroupOperationPermissionResponse getMyPermissions(@PathVariable Long groupId,
            @PathVariable Long accountId, Authentication auth) {
        return permissions.getMyPermissions(groupId, accountId, currentUser(auth));
    }

    @PutMapping("/{userId}")
    public GroupOperationPermissionResponse setPermissions(@PathVariable Long groupId,
            @PathVariable Long accountId, @PathVariable Long userId,
            @RequestBody SetGroupOperationPermissionRequest request, Authentication auth) {
        return permissions.setPermissions(groupId, accountId, userId,
            request.ownOperations(), request.otherOperations(), currentUser(auth));
    }
}
