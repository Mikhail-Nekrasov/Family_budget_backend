package fi.haagahelia.accounting.api.dto;

import java.time.Instant;
import java.time.LocalDateTime;

public record GroupResponse(Long id, String name, Long ownerId, LocalDateTime createdAt, Instant archivedAt, Mode mode,
    String description, String iconKey, String iconColor) {
    public enum Mode { ACTIVE, READ_ONLY, ARCHIVED }
}
