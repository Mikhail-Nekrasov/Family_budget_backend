package fi.haagahelia.accounting.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Version;

@Entity
public class Account {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long account_id;
    @Column(
        name = "sync_id",
        nullable = false,
        unique = true,
        updatable = false
    )
    private UUID syncId = UUID.randomUUID();
    private String name;
    private BigDecimal amount;
    private String description;
    @Column(name = "group_color", length = 7)
    private String groupColor;
    public String getGroupColor() { return groupColor; }
    public void setGroupColor(String color) {
        if (group == null) throw new IllegalStateException("Group account is required");
        groupColor = color;
    }

    @Column(name = "opening_balance")
    private BigDecimal openingBalance;

    public BigDecimal getOpeningBalance() { return openingBalance; }

    public void setOpeningBalance(BigDecimal openingBalance) {
        if (group == null) throw new IllegalStateException("Opening balance metadata belongs to a group account");
        this.openingBalance = openingBalance;
    }

    @Column(name = "currency_code", nullable = false, length = 3)
    private String currencyCode = "EUR";

    @Column(name = "icon_key", nullable = false, length = 64)
    private String iconKey = "cash";

    @Column(name = "archived_at")
    private Instant archivedAt;

    @Version
    private Long version;

    @OneToMany(cascade = {CascadeType.PERSIST, CascadeType.MERGE}, mappedBy = "account")
    private List<Entry> entries = new ArrayList<>();

    @OneToMany(mappedBy = "fromAccount")
    private List<Transfer> fromTransfers = new ArrayList<>();

    @OneToMany(mappedBy = "toAccount")
    private List<Transfer> toTransfers = new ArrayList<>();

    @ManyToOne
    @JoinColumn(name = "user_id")
    private User user;

    @ManyToOne
    @JoinColumn(name = "group_id", updatable = false)
    private BudgetGroup group;


    public Account() {
    }

    public Account(String name, BigDecimal amount, String description, User user) {
        this.name = name;
        this.amount = amount;
        this.description = description;
        this.user = user;
    }

    public static Account forGroup(String name, BigDecimal amount, String description, BudgetGroup group) {
        if (group == null) throw new IllegalArgumentException("Group is required");
        Account account = new Account(name, amount, description, null);
        account.group = group;
        account.openingBalance = amount;
        return account;
    }

    public BudgetGroup getGroup() {
        return group;
    }

    public boolean isGroupOwned() {
        return group != null;
    }

    public Long getVersion() {
        return version;
    }

    public Long getAccount_id() {
        return account_id;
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

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public List<Entry> getEntries() {
        return entries;
    }

    public void setEntries(List<Entry> entries) {
        this.entries = entries;
    }

    public List<Transfer> getFromTransfers() {
        return fromTransfers;
    }

    public void setFromTransfers(List<Transfer> fromTransfers) {
        this.fromTransfers = fromTransfers;
    }

    public List<Transfer> getToTransfers() {
        return toTransfers;
    }

    public void setToTransfers(List<Transfer> toTransfers) {
        this.toTransfers = toTransfers;
    }

    public User getUser() {
        return this.user;
    }

    public void setUser(User user) {
        if (group != null && user != null) {
            throw new IllegalStateException("A group account cannot have a personal owner");
        }
        this.user = user;
    }

    public void assignSyncId(UUID syncId) {
        if (account_id != null) {
            throw new IllegalStateException(
                "Cannot change sync ID of a persisted account"
            );
        }

        if (syncId == null) {
            throw new IllegalArgumentException("Sync ID is required");
        }

        this.syncId = syncId;
    }

    public String getCurrencyCode() {
        return currencyCode;
    }

    public void setCurrencyCode(String currencyCode) {
        this.currencyCode = currencyCode;
    }

    public String getIconKey() {
        return iconKey;
    }

    public void setIconKey(String iconKey) {
        this.iconKey = iconKey;
    }

    public Instant getArchivedAt() {
        return archivedAt;
    }

    public void setArchivedAt(Instant archivedAt) {
        this.archivedAt = archivedAt;
    }

    @Override
    public String toString() {
        return this.name;
    }

}
