package fi.haagahelia.accounting.api.dto;

public record GroupSyncMembership(GroupResponse group, boolean showInPersonalBudget, boolean selectedInSummary) {}
