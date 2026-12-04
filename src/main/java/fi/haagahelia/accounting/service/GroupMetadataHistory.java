package fi.haagahelia.accounting.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import tools.jackson.databind.json.JsonMapper;

@Service
public class GroupMetadataHistory {
    private final BudgetGroupRepository groups;
    private final GroupAuditEventRepository journal;
    private final JsonMapper json;
    public GroupMetadataHistory(BudgetGroupRepository groups, GroupAuditEventRepository journal, JsonMapper json) {
        this.groups = groups; this.journal = journal; this.json = json;
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Long groupId, User actor, String action, Long id, UUID syncId, Long accountId, Object before, Object after) {
        journal.saveAndFlush(new GroupAuditEvent(groups.getReferenceById(groupId), actor, action, id, syncId,
            accountId, null, null, null, before == null ? null : json.writeValueAsString(before),
            after == null ? null : json.writeValueAsString(after), false));
    }
}
