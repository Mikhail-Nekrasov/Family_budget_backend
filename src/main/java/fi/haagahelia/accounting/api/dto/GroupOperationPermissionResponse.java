package fi.haagahelia.accounting.api.dto;

public record GroupOperationPermissionResponse(
    Long userId, boolean ownOperations, boolean otherOperations
) {}
