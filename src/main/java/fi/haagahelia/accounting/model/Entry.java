package fi.haagahelia.accounting.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Version;

@Entity
public class Entry {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(
        name = "sync_id",
        nullable = false,
        unique = true,
        updatable = false
    )
    private UUID syncId = UUID.randomUUID();
    private String title;
    @Enumerated(EnumType.STRING)
    private EntryType type; // "income" or "expense"
    private BigDecimal amount;
    private LocalDateTime dateTime;
    private String description;
    @Version
    private Long version;

    @ManyToOne
    @JoinColumn(name = "category_id")
    private Category category;

    @ManyToOne
    @JoinColumn(name = "account_id")
    private Account account;

    @ManyToOne
    @JoinColumn(name = "user_id")
    private User user;
    

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "last_edited_by")
    private User lastEditedBy;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "group_id")
    private BudgetGroup group;

    public void moveToBudget(Account account, Category category) {
        this.account=account; this.category=category;
        this.user=account.getUser(); this.group=account.getGroup();
    }

    public BudgetGroup getGroup() { return group; }

    public static Entry forGroup(String title, EntryType type, BigDecimal amount,
            LocalDateTime dateTime, String description, Category category, Account account, BudgetGroup group) {
        if (group == null) throw new IllegalArgumentException("Group is required");
        Entry entry = new Entry(title, type, amount, dateTime, description, category, account, null);
        entry.group = group;
        return entry;
    }

    public User getLastEditedBy() {
        return lastEditedBy;
    }

    public void setLastEditedBy(User lastEditedBy) {
        this.lastEditedBy = lastEditedBy;
    }

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by", updatable = false)
    private User createdBy;

    @Column(name = "recorded_at", updatable = false)
    private java.time.Instant recordedAt;

    public User getCreatedBy() { return createdBy; }
    public java.time.Instant getRecordedAt() { return recordedAt; }

    public void recordCreation(User actor) {
        if (id != null || createdBy != null || recordedAt != null) {
            throw new IllegalStateException("Operation creation metadata is already fixed");
        }
        if (actor == null) throw new IllegalArgumentException("Operation author is required");
        createdBy = actor;
        recordedAt = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    public Entry() {}

    public Entry(String title, EntryType type, BigDecimal amount, LocalDateTime dateTime, String description,
            Category category, Account account, User user) {
        this.title = title;
        this.type = type;
        this.amount = amount;
        this.dateTime = dateTime;
        this.description = description;
        this.category = category;
        this.account = account;
        this.user = user;
    }

    public Long getId() {
        return id;
    }

    public UUID getSyncId() {
        return syncId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public EntryType getType() {
        return type;
    }

    public void setType(EntryType type) {
        this.type = type;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public LocalDateTime getDateTime() {
        return dateTime;
    }

    public String getFormattedDateTime() {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("dd.MM HH:mm");
        return this.dateTime.format(formatter);
    }

    public String getDateTimeForInput() {
        if (dateTime == null) return "";
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
        return dateTime.format(formatter);
    }

    public void setDateTime(LocalDateTime dateTime) {
        this.dateTime = dateTime;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Category getCategory() {
        return category;
    }

    public void setCategory(Category category) {
        this.category = category;
    }

    public Account getAccount() {
        return account;
    }

    public void setAccount(Account account) {
        this.account = account;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        if (group != null && user != null) throw new IllegalStateException("A group entry cannot have a personal owner");
        this.user = user;
    }

    public Long getVersion() {
        return version;
    }

    public void assignSyncId(UUID syncId) {
        if (id != null) {
            throw new IllegalStateException(
                "Cannot change sync ID of a persisted entry"
            );
        }

        if (syncId == null) {
            throw new IllegalArgumentException("Sync ID is required");
        }

        this.syncId = syncId;
    }
}
