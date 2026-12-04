package fi.haagahelia.accounting.api.dto;

import java.time.LocalDateTime;

import fi.haagahelia.accounting.model.GroupMemberRole;

public record GroupMemberResponse(
    Long userId,
    String username,
    boolean owner,
    GroupMemberRole role,
    LocalDateTime joinedAt
) {
}