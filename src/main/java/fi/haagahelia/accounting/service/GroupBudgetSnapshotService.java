package fi.haagahelia.accounting.service;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.TransferView;
import fi.haagahelia.accounting.api.dto.GroupBudgetSnapshot;
import fi.haagahelia.accounting.api.dto.GroupBudgetSnapshot.SharedHistory;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.AccountState;
import fi.haagahelia.accounting.api.dto.PageResponse;
import fi.haagahelia.accounting.model.User;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class GroupBudgetSnapshotService {
    private static final int PAGE_SIZE = 100;
    private final GroupService groups;
    private final GroupFinanceService finance;
    private final PersonalShareService personalShares;
    private final CrossBudgetTransferService crossTransfers;
    private final JsonMapper json;

    public GroupBudgetSnapshotService(GroupService groups, GroupFinanceService finance,
            PersonalShareService personalShares, CrossBudgetTransferService crossTransfers, JsonMapper json) {
        this.groups = groups;
        this.finance = finance;
        this.personalShares = personalShares;
        this.crossTransfers = crossTransfers;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public GroupBudgetSnapshot get(Long groupId, User actor) {
        var group = groups.getGroup(groupId, actor);
        Instant capturedAt = Instant.now();
        var preference = groups.getDisplayPreference(groupId, actor);
        var accounts = finance.accounts(groupId, actor);
        var ownedAccountKeys = accounts.stream().map(AccountState::syncId).collect(Collectors.toSet());
        var shared = personalShares.list(groupId, actor).stream()
            .map(share -> new SharedHistory(share,
                allPages(page -> personalShares.operations(groupId, share.id(), actor, true, page, PAGE_SIZE))))
            .toList();

        List<TransferView> groupTransferSides = new ArrayList<>();
        for (var transfer : allPages(page -> crossTransfers.list(groupId, actor, false, page, PAGE_SIZE))) {
            var legs = transfer.legs().stream()
                .filter(leg -> ownedAccountKeys.contains(leg.accountSyncId()) && !leg.deleted())
                .toList();
            if (!legs.isEmpty()) {
                groupTransferSides.add(new TransferView(transfer.syncId(), transfer.version(), transfer.createdByUserId(),
                    transfer.recordedAt(), transfer.dateTime(), transfer.description(), legs, false));
            }
        }

        return new GroupBudgetSnapshot(group, capturedAt, preference.showInPersonalBudget(), accounts,
            finance.categories(groupId, actor), allPages(page -> finance.entries(groupId, actor, page, PAGE_SIZE)),
            allPages(page -> finance.transfers(groupId, actor, page, PAGE_SIZE)), groupTransferSides, shared);
    }

    public String validator(GroupBudgetSnapshot snapshot, User actor) {
        ObjectNode content = json.valueToTree(snapshot);
        content.remove("capturedAt");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((actor.getId() + ":").getBytes(StandardCharsets.UTF_8));
            // A weak validator denotes equivalent budget data across different capture times.
            return "W/\"" + HexFormat.of().formatHex(digest.digest(json.writeValueAsBytes(content))) + "\"";
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static <T> List<T> allPages(IntFunction<PageResponse<T>> fetchPage) {
        List<T> result = new ArrayList<>();
        PageResponse<T> page = fetchPage.apply(0);
        result.addAll(page.content());
        for (int index = 1; index < page.totalPages(); index++) {
            result.addAll(fetchPage.apply(index).content());
        }
        return result;
    }
}
