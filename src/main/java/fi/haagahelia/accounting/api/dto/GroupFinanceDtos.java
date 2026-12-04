package fi.haagahelia.accounting.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import fi.haagahelia.accounting.model.EntryType;
import tools.jackson.databind.JsonNode;

public final class GroupFinanceDtos {
    private GroupFinanceDtos() {}
    public record AccountWrite(UUID syncId, Long expectedVersion, String name, BigDecimal openingBalance,
        String currencyCode, String description, String iconKey) {}
    public record ArchiveWrite(Long expectedVersion, Boolean archived) {}
    public record BalanceWrite(Long expectedVersion, BigDecimal balance, String reason) {}
    public record EntryWrite(UUID syncId, Long expectedVersion, String title, EntryType type,
        BigDecimal amount, LocalDateTime dateTime, String description, Long accountId, Long categoryId) {}
    public record TransferWrite(UUID syncId, Long expectedVersion, Long fromAccountId, Long toAccountId,
        BigDecimal amount, BigDecimal targetAmount, LocalDateTime dateTime, String description) {}
    public record DeleteWrite(Long expectedVersion) {}
    public record AccountState(Long id, UUID syncId, Long version, String name, BigDecimal balance,
        String currencyCode, BigDecimal openingBalance, String description, String iconKey, Instant archivedAt, String color) {}
    public record CategoryState(Long id, UUID syncId, Long version, String name, EntryType type, String defaultKey, java.util.Map<String, String> nameOverrides, String color, String iconKey) {}
    public record EntryState(Long id, UUID syncId, Long version, String title, EntryType type,
        BigDecimal amount, LocalDateTime dateTime, String description, Long accountId, String accountName,
        String currencyCode, Long categoryId, String categoryName, Long createdByUserId, String createdByUsername,
        Instant recordedAt, Long lastEditedByUserId) {}
    public record TransferState(Long id, UUID syncId, Long version, Long fromAccountId, String fromAccountName,
        Long toAccountId, String toAccountName, BigDecimal amount, BigDecimal targetAmount,
        String sourceCurrencyCode, String targetCurrencyCode, LocalDateTime dateTime, String description,
        Long createdByUserId, String createdByUsername, Instant recordedAt) {}
    public record Mutation(Object operation, List<AccountState> accounts) {}
    public record DeletionPrevented(Long id, Long version, boolean deleted, String reason, Object serverVersion) {}
    public record Deleted(Long id, Long version, boolean deleted) {}
    public record AuditState(Long id, Long actorId, String actorUsername, Instant occurredAt,
        String action, Long entityId, JsonNode beforeState, JsonNode afterState) {}
    public record BalanceState(Long accountId, BigDecimal balance, String reason) {}
}
