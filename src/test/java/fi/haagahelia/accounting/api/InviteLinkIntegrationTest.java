package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.InviteLinks;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;

class InviteLinkIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired InviteLinks links;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;
    @Autowired fi.haagahelia.accounting.service.GroupService directoryService;

    @Test void onlyOwnerSeesRequestsAndDirectoryIncludesOnlyMemberships() {
        long id = create();
        User guest = createUser("inbox_guest");
        String token = links.create(id, owner).url().split("#")[1];
        assertTrue(directoryService.directory(guest).isEmpty());
        assertNull(links.inbox(owner).links().get(0).link().applicant());
        links.open(token, guest, true);
        assertTrue(links.inbox(guest).links().isEmpty());
        var row = links.inbox(owner).links().get(0);
        assertEquals(id, row.groupId());
        assertEquals(guest.getId(), row.link().applicant());
        links.decide(id, row.link().id(), owner, true, guest.getId());
        assertTrue(links.inbox(owner).links().isEmpty());
        membershipRepository.flush();
        // Compare both reads at database precision, without cached nanosecond timestamps.
        entityManager.clear();
        var item = directoryService.directory(guest).get(0);
        assertEquals(directoryService.getGroup(id, guest), item.group());
        assertEquals(directoryService.getMembers(id, guest), item.members());
    }

    private long create() {
        BudgetGroup group = groupRepository.saveAndFlush(new BudgetGroup("Link group", owner));
        membershipRepository.saveAndFlush(new GroupMembership(group, owner));
        return group.getId();
    }

    @Test void ownerApprovalIsRequired() {
        long id = create();
        User guest = createUser("link_guest");
        String token = links.create(id,owner).url().split("#")[1];
        var preview = links.open(token,guest,false);
        assertFalse(preview.member());
        assertEquals(Math.floorMod(owner.getId(), 18), preview.invitedByAvatarIndex());
        assertEquals(owner.getUsername(), preview.invitedBy());
        var link = links.list(id,owner).get(0);
        assertEquals("Link group", link.groupName());
        assertEquals(link.expires(), preview.expires());
        assertEquals(link.iconKey(), preview.iconKey());
        assertNull(links.list(id,owner).get(0).applicant());
        links.open(token,guest,true);
        assertFalse(membershipRepository.existsByGroup_IdAndUser(id,guest));
        var request = links.list(id,owner).get(0);
        assertEquals(guest.getId(), request.applicant());
        links.decide(id,request.id(),owner,true,guest.getId());
        membershipRepository.flush();
        assertTrue(membershipRepository.existsByGroup_IdAndUser(id,guest));
        assertTrue(links.list(id,owner).isEmpty());
    }

    @Test void consumedLinkCannotBeReused() {
        long id = create();
        var first = createUser("first_link_guest");
        var second = createUser("second_link_guest");
        String token = links.create(id,owner).url().split("#")[1];
        links.open(token,first,true);
        assertThrows(ResponseStatusException.class, () -> links.open(token,second,true));
    }

    @Test void onlyOwnerMayCreate() {
        long id = create();
        var guest = createUser("link_not_owner");
        assertThrows(ResponseStatusException.class, () -> links.create(id,guest));
    }

    @Test void revokedLinkCannotBeOpened() {
        long id = create();
        String token = links.create(id,owner).url().split("#")[1];
        links.decide(id,links.list(id,owner).get(0).id(),owner,false,null);
        assertThrows(ResponseStatusException.class, () -> links.open(token,owner,false));
    }

    @Test void maximumTenOutstanding() {
        long id = create();
        for (int i=0;i<10;i++) links.create(id,owner);
        assertThrows(ResponseStatusException.class, () -> links.create(id,owner));
    }

    @Test void expiredLinkCannotBePreviewedOrSubmitted() {
        long id = create();
        var guest = createUser("expired_guest");
        String token = links.create(id, owner).url().split("#")[1];
        assertEquals(1, entityManager.createNativeQuery(
                "update group_invite_link set expires_ms = 1 where group_id = ?1")
                .setParameter(1, id).executeUpdate());
        for (boolean submit : new boolean[]{false, true}) {
            var error = assertThrows(ResponseStatusException.class, () -> links.open(token, guest, submit));
            assertEquals(404, error.getStatusCode().value());
        }
        assertTrue(links.list(id, owner).isEmpty());
        assertTrue(directoryService.directory(guest).isEmpty());
    }

    @Test void pendingApplicantCannotConsumeAnotherLink() {
        long id = create();
        var guest = createUser("repeat_guest");
        String first = links.create(id, owner).url().split("#")[1];
        String second = links.create(id, owner).url().split("#")[1];
        links.open(first, guest, true);
        var error = assertThrows(ResponseStatusException.class, () -> links.open(second, guest, true));
        assertEquals(409, error.getStatusCode().value());
        assertEquals(1, links.list(id, owner).stream().filter(l -> guest.getId().equals(l.applicant())).count());
        assertFalse(links.open(second, guest, false).member());
    }
}
