package fi.haagahelia.accounting.api.dto;

import java.time.LocalDateTime;

public record GroupInvitationResponse(
    Long id,
    Long groupId,
    String groupName,
    String invitedUsername,
    String invitedByUsername,
    LocalDateTime createdAt,
    String groupDescription,
    long memberCount,
    String iconKey,
    String iconColor,
    int invitedByAvatarIndex
) {
    // Keep in sync with the stable palette order in the mobile client.
    public static int avatarIndex(long userId) {
        return Math.floorMod(userId, 18);
    }
}