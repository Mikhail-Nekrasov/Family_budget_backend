package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;

class AvatarIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired UserAvatars avatars;
    @Autowired InviteLinks links;

    private String jpeg(int size) throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB), "jpg", bytes);
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    @Test void linkPreviewAndRequestDoNotGrantGeneralReadAccess() throws Exception {
        var guest = createUser("photo_guest");
        var group = groupRepository.saveAndFlush(new BudgetGroup("Pictures", owner));
        membershipRepository.saveAndFlush(new GroupMembership(group, owner));
        var saved = avatars.change(owner, "none", jpeg(320));
        var versions = List.of(UUID.fromString(saved.get("version")));
        assertEquals(saved.get("version"), avatars.versions(owner.getId()).get("u" + owner.getId()));
        assertTrue(avatars.images(guest.getId(), versions).isEmpty());
        String token = links.create(group.getId(), owner).url().split("#")[1];
        assertEquals(saved.get("image"), links.open(token, guest, false).invitedByPhoto());
        var other = avatars.change(guest, "none", jpeg(320));
        links.open(token, guest, true);
        var link = links.list(group.getId(), owner).get(0);
        assertEquals(other.get("version"), avatars.versions(owner.getId()).get("r" + link.id()));
        assertTrue(avatars.images(guest.getId(), versions).isEmpty());
        links.decide(group.getId(), link.id(), owner, true, guest.getId());
        membershipRepository.flush();
        assertEquals(saved.get("image"), avatars.images(guest.getId(), versions).get(saved.get("version")));
        avatars.change(owner, saved.get("version"), null);
        assertTrue(avatars.images(guest.getId(), versions).isEmpty());
    }

    @Test void validatesJpegAndRejectsStaleUpdates() throws Exception {
        assertThrows(ResponseStatusException.class, () -> avatars.change(owner,"none","bad"));
        assertThrows(ResponseStatusException.class, () -> avatars.change(owner,"none",jpeg(321)));
        var first = avatars.change(owner,"none",jpeg(320));
        var second = avatars.change(owner,first.get("version"),jpeg(320));
        assertNotEquals(first.get("version"), second.get("version"));
        assertThrows(ResponseStatusException.class, () -> avatars.change(owner,first.get("version"),null));
    }
}
