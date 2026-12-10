package fi.haagahelia.accounting.api.dto;

import java.time.Instant;

import fi.haagahelia.accounting.model.GroupMemberRole;

public record GroupMemberResponse(
    Long userId,
    String username,
    boolean owner,
    GroupMemberRole role,
    Instant joinedAt
) {
}