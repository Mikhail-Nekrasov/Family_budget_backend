package fi.haagahelia.accounting.api.dto;

public record GroupDisplayPreference(Boolean showInPersonalBudget, Boolean selectedInSummary) {
    public GroupDisplayPreference(Boolean showInPersonalBudget) {
        this(showInPersonalBudget, null);
    }
}
