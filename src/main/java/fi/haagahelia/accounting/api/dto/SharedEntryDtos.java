package fi.haagahelia.accounting.api.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import fi.haagahelia.accounting.model.EntryType;

public final class SharedEntryDtos {
    private SharedEntryDtos() {}
    public record Write(UUID syncId, Long expectedVersion, String title, EntryType type, BigDecimal amount,
        LocalDateTime dateTime, String description, Long categoryId, String defaultKey, @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Integer offsetMinutes) {
        public Write(UUID syncId, Long expectedVersion, String title, EntryType type, BigDecimal amount,
                LocalDateTime dateTime, String description, Long categoryId, String defaultKey) {
            this(syncId, expectedVersion, title, type, amount, dateTime, description, categoryId, defaultKey, null);
        }
    }
    public record CategoryChoice(Long categoryId, UUID syncId, String defaultKey, String name, EntryType type, String ownerUsername, String iconKey, String color) {}
}
