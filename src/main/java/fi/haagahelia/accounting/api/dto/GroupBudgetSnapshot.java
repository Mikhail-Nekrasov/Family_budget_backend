package fi.haagahelia.accounting.api.dto;

import java.time.Instant;
import java.util.List;

import fi.haagahelia.accounting.api.dto.CrossBudgetDtos.TransferView;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.AccountState;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.CategoryState;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.EntryState;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.TransferState;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Operation;
import fi.haagahelia.accounting.api.dto.PersonalShareDtos.Share;

public record GroupBudgetSnapshot(
    GroupResponse group,
    Instant capturedAt,
    boolean showInPersonalBudget,
    List<AccountState> accounts,
    List<CategoryState> categories,
    List<EntryState> entries,
    List<TransferState> transfers,
    List<TransferView> crossBudgetTransfers,
    List<SharedHistory> shares
) {
    public record SharedHistory(Share account, List<Operation> operations) {}
}
