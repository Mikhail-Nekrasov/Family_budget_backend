package fi.haagahelia.accounting.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public final class CrossBudgetDtos {
    private CrossBudgetDtos() {}
    public record TransferWrite(UUID syncId,Long expectedVersion,Long fromAccountId,Long toAccountId,
        BigDecimal amount,BigDecimal targetAmount,LocalDateTime dateTime,String description) {}
    public enum Direction { OUTGOING, INCOMING }
    public record Leg(Long accountId,UUID accountSyncId,String name,String currencyCode,BigDecimal amount,boolean active,boolean deleted,Direction direction) {}
    public record TransferView(UUID syncId,Long version,Long createdByUserId,Instant recordedAt,
        LocalDateTime dateTime,String description,List<Leg> legs,boolean deleted) {}
    public record MoveEdit(String title, BigDecimal amount, LocalDateTime dateTime, String description, Integer offsetMinutes) {}
    public record Move(Long expectedVersion, Long targetAccountId, Long categoryId, String defaultKey, @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) MoveEdit edit) {
        public Move(Long expectedVersion, Long targetAccountId, Long categoryId, String defaultKey) {
            this(expectedVersion, targetAccountId, categoryId, defaultKey, null);
        }
    }
    public record Moved(UUID syncId,Long version,String destination) {}
}
