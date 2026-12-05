package fi.haagahelia.accounting.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class PersonalShareDtos {
    private PersonalShareDtos() {}
    public record Open(Long expectedVersion, boolean revealAllHistory, boolean confirmDisclosure) {}
    public record Share(Long id, Long version, Long accountId, UUID accountSyncId, Long ownerId, String ownerUsername,
        String name, String currencyCode, String iconKey, String color, boolean active, boolean balanceVisible, BigDecimal balance,
        Instant openedAt, Instant closedAt, boolean revealedAllInCurrentPeriod, boolean previouslyRevealedAll) {}
    public record Operation(String entityType, UUID syncId, Long sourceVersion, Long revision, boolean deleted, JsonNode data) {}
    public record ShareAudit(Long id, UUID accountSyncId, String name, boolean active, Instant openedAt, Instant closedAt, boolean revealedAll) {}
}
