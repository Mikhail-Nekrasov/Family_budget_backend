package fi.haagahelia.accounting.api.dto;

import java.util.UUID;
import fi.haagahelia.accounting.model.EntryType;

public final class GroupMetadataDtos {
    private GroupMetadataDtos() {}
    public record CategoryCreate(UUID syncId, String name, EntryType type, String color, String iconKey) {}
    public record CategoryRename(Long expectedVersion, String name, String language) {}
    public record Appearance(Long expectedVersion, String color, String iconKey) {}
}
