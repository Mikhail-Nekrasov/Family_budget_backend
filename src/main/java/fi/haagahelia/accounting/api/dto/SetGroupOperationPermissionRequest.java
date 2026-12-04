package fi.haagahelia.accounting.api.dto;

public record SetGroupOperationPermissionRequest(Boolean ownOperations, Boolean otherOperations) {}
