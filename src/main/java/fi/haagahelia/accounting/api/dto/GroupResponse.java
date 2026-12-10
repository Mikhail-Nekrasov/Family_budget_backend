package fi.haagahelia.accounting.api.dto;

import java.time.Instant;


public record GroupResponse(Long id, String name, Long ownerId, Instant createdAt, Instant archivedAt, Mode mode,
    String description, String iconKey, String iconColor) {
    public enum Mode { ACTIVE, READ_ONLY, ARCHIVED }
}
