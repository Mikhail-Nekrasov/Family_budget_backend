package fi.haagahelia.accounting.api.dto;

import java.time.Instant;

/** A single immutable client event; editable transaction dates remain in mutation. */
public record TimedPersonalSyncRequest<T>(T mutation, EventTime eventTime) {
    public record EventTime(Instant createdAt, Instant occurredAt) {}
}
