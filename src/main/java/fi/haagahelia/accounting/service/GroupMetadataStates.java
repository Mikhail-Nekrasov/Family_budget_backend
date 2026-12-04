package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.model.*;

final class GroupMetadataStates {
    private GroupMetadataStates() {}
    static AccountState account(Account a) {
        return new AccountState(a.getAccount_id(), a.getSyncId(), a.getVersion(), a.getName(), a.getAmount(),
            a.getCurrencyCode(), a.getOpeningBalance(), a.getDescription(), a.getIconKey(), a.getArchivedAt(), a.getGroupColor());
    }
    static CategoryState category(Category c) {
        return new CategoryState(c.getCategory_id(), c.getSyncId(), c.getVersion(), c.getName(), c.getType(),
            c.getDefaultKey(), c.getGroupNameOverrides(), c.getGroupColor(), c.getGroupIconKey());
    }
}
