package fi.haagahelia.accounting.model;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import jakarta.persistence.Convert;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Version;

@Entity
public class Category {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long category_id;
    @Column(
        name = "sync_id",
        nullable = false,
        unique = true,
        updatable = false
    )
    private UUID syncId = UUID.randomUUID();
    private String name;

    @Column(name = "default_key", length = 64, updatable = false)
    private String defaultKey;
    @Version
    private Long version;

    @Enumerated(EnumType.STRING)
    private EntryType type;

    @OneToMany(cascade = {CascadeType.PERSIST, CascadeType.MERGE}, mappedBy = "category")
    private List<Entry> entries;

    @ManyToOne
    @JoinColumn(name = "user_id")
    private User user;

    @ManyToOne
    @JoinColumn(name = "group_id", updatable = false)
    private BudgetGroup group;

    @Column(name = "group_color", length = 7)
    private String groupColor;
    @Column(name = "group_icon_key", length = 64)
    private String groupIconKey;
    @Convert(converter = GroupCategoryNamesConverter.class)
    @Column(name = "group_name_overrides", columnDefinition = "text")
    private Map<String, String> groupNameOverrides;

    public String getGroupColor() { return groupColor; }
    public String getGroupIconKey() { return groupIconKey; }
    public Map<String, String> getGroupNameOverrides() {
        return groupNameOverrides == null ? Map.of() : Map.copyOf(groupNameOverrides);
    }
    public void setGroupAppearance(String color, String iconKey) {
        if (group == null) throw new IllegalStateException("Group category is required");
        groupColor = color; groupIconKey = iconKey;
    }
    public void renameGroupDefault(String language, String name) {
        if (group == null || defaultKey == null) throw new IllegalStateException("Default group category is required");
        var names = new TreeMap<>(getGroupNameOverrides());
        if (name == null) names.remove(language); else names.put(language, name);
        groupNameOverrides = names;
    }

    public Category() {
    }

    public Category(String name, EntryType type, User user) {
        this.name = name;
        this.type = type;
        this.user = user;
    }

    public static Category fromTemplate(String name, EntryType type, User user, String defaultKey) {
        Category category = new Category(name, type, user);
        category.defaultKey = defaultKey;
        return category;
    }

    public static Category forGroup(String name, EntryType type, BudgetGroup group, String defaultKey) {
        if (group == null) throw new IllegalArgumentException("Group is required");
        Category category = new Category(name, type, null);
        category.group = group;
        category.groupNameOverrides = new TreeMap<>();
        category.defaultKey = defaultKey;
        return category;
    }

    public BudgetGroup getGroup() {
        return group;
    }

    public String getDefaultKey() {
        return defaultKey;
    }

    public Long getCategory_id() {
        return category_id;
    }

    public UUID getSyncId() {
        return syncId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public List<Entry> getEntries() {
        return entries;
    }

    public void setEntries(List<Entry> entries) {
        this.entries = entries;
    }

    public EntryType getType() {
        return type;
    }

    public void setType(EntryType type) {
        this.type = type;
    }

    public User getUser() {
        return this.user;
    }

    public void setUser(User user) {
        if (group != null && user != null) {
            throw new IllegalStateException("A group category cannot have a personal owner");
        }
        this.user = user;
    }

    public Long getVersion() {
        return version;
    }

    public boolean isGlobal() {
        return this.user == null && this.group == null;
    }

    public void assignSyncId(UUID syncId) {
        if (category_id != null) {
            throw new IllegalStateException(
                "Cannot change sync ID of a persisted category"
            );
        }

        if (syncId == null) {
            throw new IllegalArgumentException("Sync ID is required");
        }

        this.syncId = syncId;
    }

    @Override
    public String toString() {
        return this.name;
    }

}
