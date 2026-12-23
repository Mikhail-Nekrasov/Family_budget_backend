package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import fi.haagahelia.accounting.service.*;
import fi.haagahelia.accounting.model.*;
import org.springframework.jdbc.core.JdbcTemplate;

class AccountSecurityPostgresTest extends AbstractGroupApiIntegrationTest {
    @Autowired AccountErasure erasure;
    @Autowired JdbcTemplate db;
    @Autowired MobileRefreshTokenService tokens;

    @Test void archivesRemainingGroupsAndRejectsDeletedDevice() {
        var group=groupRepository.saveAndFlush(new BudgetGroup("History",owner));
        var id=owner.getId();
        var token=tokens.issue(owner.getUsername());
        userRepository.flush();
        erasure.erase(owner);
        userRepository.flush();
        assertTrue(tokens.erased(token));
        assertNull(userRepository.findByUsername("group_api_owner"));
        assertNotNull(db.queryForObject("select archived_at from budget_group where id=?",Object.class,group.getId()));
        assertEquals(0,db.queryForObject("select count(*) from group_membership where user_id=?",Integer.class,id));
    }

    @Test void revokedDeviceCanOnlyDetectDeletionAfterErasure() {
        var token = tokens.issue(owner.getUsername());
        var digest = MobileRefreshTokenService.hash(token);
        userRepository.flush();
        tokens.revoke(token);
        assertFalse(tokens.erasedReceipt(digest));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> tokens.resolveUsername(token));
        erasure.erase(owner);
        userRepository.flush();
        assertTrue(tokens.erasedReceipt(digest));
        assertTrue(tokens.erased(token));
        assertFalse(tokens.erasedReceipt(MobileRefreshTokenService.hash("unknown")));
        assertFalse(tokens.erasedReceipt(null));
    }
}
