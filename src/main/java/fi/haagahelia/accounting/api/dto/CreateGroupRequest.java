package fi.haagahelia.accounting.api.dto;

public record CreateGroupRequest(
    String name, String description, String iconKey, String iconColor, Boolean showInPersonalBudget
) {
}