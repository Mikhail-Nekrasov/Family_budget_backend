package fi.haagahelia.accounting.service;

import fi.haagahelia.accounting.model.User;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountErasure {
    private final JdbcTemplate db;
    private final RegistrationEmailSender mail;
    public AccountErasure(JdbcTemplate db,RegistrationEmailSender mail){this.db=db;this.mail=mail;}

    // Preserve immutable author and audit FKs. Never reassign the old ID to a new login.
    @Transactional
    public void erase(User user) {
        long id=user.getId();
        db.queryForObject("select id from users where id=? for update",Long.class,id);
        db.update("delete from backup_transfer_history where user_id=?", id);
        db.update("delete from user_avatars where user_id=?", id);
        mail.notifyChange(user.getVerifiedEmail(),SecurityMail.Event.DELETE);
        user.setPreferredLanguage(null);
        db.update("delete from known_installation where account_id=?",id);
        String anonymous="Deleted-"+UUID.randomUUID();
        db.update("insert into erased_device select digest from mobile_erasure_receipt where account_id=? " +
                "union select token_hash from mobile_refresh_token where user_id=?", id, id);
        db.update("delete from mobile_erasure_receipt where account_id=?", id);
        db.update("delete from mobile_refresh_token where user_id=?",id);
        if (user.getVerifiedEmail() != null) db.update("delete from email_registration_code where email=?",user.getVerifiedEmail());
        db.update("delete from group_invite_link where owner_id=? or applicant=?",id,id);
        db.update("delete from group_invitation where invited_by_id=? or invited_user_id=?",id,id);
        db.update("""
            update budget_group set ownership_offer_id=null,ownership_recipient_id=null,
              archived_at=case when owner_id=? then coalesce(archived_at,current_timestamp) else archived_at end,
              version=version+1 where owner_id=? or ownership_recipient_id=?
            """,id,id,id);
        db.update("""
            insert into erased_account_ref select sync_id from account where user_id=? on conflict do nothing
            """,id);
        db.update("""
            insert into erased_account_ref select account_sync_id from personal_share where owner_id=? on conflict do nothing
            """,id);
        db.update("""
            update personal_share s set retained_color=p.settings ->> ('account:' || s.account_sync_id || ':color')
            from budget_preferences p where p.user_id=s.owner_id and s.owner_id=?
            """,id);
        db.update("""
            update personal_share_period set closed_at=clock_timestamp()
             where closed_at is null and share_id in (select s.id from personal_share s join budget_group g
              on g.id=s.group_id where s.owner_id=? or g.owner_id=?)
            """,id,id);
        db.update("update personal_share set active=false,version=version+1 where owner_id=? or group_id in (select id from budget_group where owner_id=?)",id,id);
        db.update("delete from group_membership where user_id=?",id);
        db.update("update personal_share set owner_username=? where owner_id=?",anonymous,id);
        db.update("""
            update group_disclosed_operation set data=data-'categoryOwnerUsername'
            where share_id in (select id from personal_share where owner_id=?)
            """,id);
        db.update("delete from personal_share_seed where period_id in (select p.id from personal_share_period p join personal_share s on p.share_id=s.id where s.owner_id=?)",id);
        db.update("delete from user_account_order_item where user_id=?",id);
        db.update("delete from user_account_order where user_id=?",id);
        db.execute("SET LOCAL app.private_sync = 'true'");
        db.update("delete from entry where user_id=?",id);
        db.update("""
            delete from transfer where from_account_id in (select account_id from account where user_id=?)
            and to_account_id in (select account_id from account where user_id=?)
            """,id,id);
        // Keep only the anonymized endpoint of transfers belonging to someone else.
        db.update("""
            delete from account a where a.user_id=? and not exists
              (select 1 from transfer t where t.from_account_id=a.account_id or t.to_account_id=a.account_id)
            """,id);
        db.update("""
            update account set name='Deleted account',description=null,amount=0,archived_at=current_timestamp,
             icon_key='cash',version=version+1 where user_id=?
            """,id);
        db.update("delete from category c where user_id=? and not exists(select 1 from entry e where e.category_id=c.category_id)",id);
        db.update("""
            delete from personal_event where sync_id in (select sync_id from sync_tombstone where user_id=?)
            and not exists (select 1 from entry e where e.sync_id=personal_event.sync_id)
            and not exists (select 1 from transfer t where t.sync_id=personal_event.sync_id)
            """,id);
        for(String table : java.util.List.of("sync_command","sync_change","sync_tombstone","sync_download",
                "budget_preferences","shared_account_viewer_preference","user_group_order","group_subscription_entitlement",
                "app_store_account_token","users_roles")){
            db.update("delete from "+table+" where user_id=?",id);
        }
        user.setUsername(anonymous);
        user.setPassword("!");
        user.setVerifiedEmail(null);
        user.setAppleSubject(null);
        user.setAppleOnly(false);
        user.setRegisteredAt(null);
        user.setSecurityVersion(user.getSecurityVersion()+1);
    }
}
