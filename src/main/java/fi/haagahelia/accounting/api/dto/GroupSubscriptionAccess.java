package fi.haagahelia.accounting.api.dto;

import java.time.OffsetDateTime;

public record GroupSubscriptionAccess(boolean subscriptionRequired, boolean canCreateGroups, OffsetDateTime validUntil) {}
