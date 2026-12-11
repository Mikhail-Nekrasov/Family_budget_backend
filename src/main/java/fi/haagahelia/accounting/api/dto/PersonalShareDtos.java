package fi.haagahelia.accounting.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class PersonalShareDtos {
    private PersonalShareDtos() {}
    public record Open(Long expectedVersion, boolean revealAllHistory, boolean confirmDisclosure,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean showBalance) {
        public Open(Long expectedVersion, boolean revealAllHistory, boolean confirmDisclosure) {
            this(expectedVersion, revealAllHistory, confirmDisclosure, null);
        }
    }
    public record BalanceVisibility(Boolean visible) {}
    public record AccountDisplay(boolean hidden, Instant archivedAt) {}
    public record SaveAccountDisplay(Boolean hidden, Boolean archived, Boolean importLocal) {}
    public record Share(Long id, Long version, Long accountId, UUID accountSyncId, Long ownerId, String ownerUsername,
        String name, String currencyCode, String iconKey, String color, boolean active, boolean accessGranted, boolean balanceVisible, BigDecimal balance, boolean showBalance,
        Instant openedAt, Instant closedAt, boolean revealedAllInCurrentPeriod, boolean previouslyRevealedAll, AccountDisplay display) {}
    public record Operation(String entityType, UUID syncId, Long sourceVersion, Long revision, boolean deleted, JsonNode data) {}
    public record ShareAudit(Long id, UUID accountSyncId, String name, boolean active, Instant openedAt, Instant closedAt, boolean revealedAll) {}
}
