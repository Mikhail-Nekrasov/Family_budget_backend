package fi.haagahelia.accounting.service;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;

@Service
public class CrossBudgetAccessService {
    private final GroupSubscriptionPolicy subscription;
    private final BudgetGroupRepository groups;
    private final GroupMembershipRepository members;
    private final AccountRepository accounts;
    private final GroupOperationPermissionService permissions;
    public CrossBudgetAccessService(BudgetGroupRepository groups,GroupMembershipRepository members,AccountRepository accounts,GroupOperationPermissionService permissions, GroupSubscriptionPolicy subscription) {
        this.subscription = subscription;
        this.groups=groups; this.members=members; this.accounts=accounts; this.permissions=permissions;
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public BudgetGroup group(Long id,User actor,boolean lock) {
        BudgetGroup group=(lock?groups.findByIdForUpdate(id):groups.findById(id)).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Group not found"));
        if(!members.existsByGroup_IdAndUser(id,actor)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Group access denied");
        if (lock) subscription.requireWritable(group);
        return group;
    }
    public Account account(Long id) {
        if(id==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Account is required");
        return accounts.findById(id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Account not found"));
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public void write(Long groupId,Account account,User author,User actor,boolean create) {
        if(account.getArchivedAt()!=null) throw new ResponseStatusException(HttpStatus.CONFLICT,"Account is archived");
        if(account.getUser()!=null && actor.getId().equals(account.getUser().getId())) return;
        if(create) permissions.requireCreate(groupId,account.getAccount_id(),actor);
        else permissions.requireAccountChange(groupId,account.getAccount_id(),author,actor);
    }
    public static boolean ownedGroup(Account account,Long groupId) { return account.getGroup()!=null && groupId.equals(account.getGroup().getId()); }
    public static boolean personalOwner(Account account,User actor) { return account.getUser()!=null && actor.getId().equals(account.getUser().getId()); }
}
