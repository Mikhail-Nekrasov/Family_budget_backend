package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import fi.haagahelia.accounting.api.dto.GroupMetadataDtos.*;
import fi.haagahelia.accounting.api.dto.GroupFinanceDtos.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.GroupAuditEventRepository;
import fi.haagahelia.accounting.service.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GroupMetadataApiIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private GroupService groups;
    @Autowired private GroupFinanceService finance;
    @Autowired private GroupAuditEventRepository journal;
    @Autowired private JsonMapper json;
    private BudgetGroup group;
    private User admin;
    private User member;
    private User outsider;
    private Account account;
    private Category template;
    private String root() { return "/api/groups/" + group.getId(); }
    private ResultActions send(User actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mockMvc.perform(request.with(user(actor.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
    private JsonNode tree(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    private long create(String name) throws Exception {
        return tree(send(owner, post(root() + "/owned-categories/commands/" + UUID.randomUUID()),
            new CategoryCreate(UUID.randomUUID(), name, EntryType.EXPENSE, "#AABBCC", "cart")).andExpect(status().isCreated())).path("id").longValue();
    }
    private ResultActions rename(User actor, long id, long version, String name, String language) throws Exception {
        return send(actor, put(root() + "/owned-categories/" + id + "/commands/" + UUID.randomUUID()), new CategoryRename(version, name, language));
    }
    private ResultActions deleteCategory(long id, long version) throws Exception {
        return send(owner, post(root() + "/owned-categories/" + id + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(version));
    }
    private ResultActions deleteAccount(long version) throws Exception {
        return send(owner, post(root() + "/owned-accounts/" + account.getAccount_id() + "/delete/commands/" + UUID.randomUUID()), new DeleteWrite(version));
    }
    private EntryWrite expense(long categoryId, Long version, UUID syncId) {
        return new EntryWrite(syncId, version, "Expense", EntryType.EXPENSE, BigDecimal.TEN,
            LocalDateTime.of(2026, 12, 3, 10, 0), "", account.getAccount_id(), categoryId);
    }
    @BeforeEach
    void fixture() {
        group = groupRepository.findById(groups.createGroup("Metadata", owner).id()).orElseThrow();
        admin = createUser("metadata_admin"); member = createUser("metadata_member"); outsider = createUser("metadata_outsider");
        GroupMembership manager = new GroupMembership(group, admin); manager.setRole(GroupMemberRole.ADMIN);
        membershipRepository.save(manager); membershipRepository.saveAndFlush(new GroupMembership(group, member));
        account = accountRepository.saveAndFlush(Account.forGroup("Cash", new BigDecimal("100"), "", group));
        template = categoryRepository.findGroupCategories(group.getId()).stream().filter(c -> c.getType() == EntryType.EXPENSE).findFirst().orElseThrow();
    }

    @Test
    void administratorsCreateSharedCategoriesButOrdinaryMembersCannot() throws Exception {
        CategoryCreate request = new CategoryCreate(UUID.randomUUID(), "Food", EntryType.EXPENSE, "#AABBCC", "cart");
        UUID command = UUID.randomUUID();
        send(member, post(root() + "/owned-categories/commands/" + command), request).andExpect(status().isForbidden());
        String first = send(admin, post(root() + "/owned-categories/commands/" + command), request).andExpect(status().isCreated())
            .andExpect(jsonPath("$.color").value("#AABBCC")).andExpect(jsonPath("$.iconKey").value("cart")).andReturn().getResponse().getContentAsString();
        send(admin, post(root() + "/owned-categories/commands/" + command), request).andExpect(status().isCreated()).andExpect(content().json(first));
        assertEquals(39, categoryRepository.findGroupCategories(group.getId()).size());
        mockMvc.perform(get(root() + "/owned-categories").with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(39));
    }

    @Test
    void defaultRenamesArePerLanguageAndCanBeResetIndependently() throws Exception {
        long id = template.getCategory_id(); String original = template.getName();
        rename(owner, id, 0, "My food", "en").andExpect(status().isOk()).andExpect(jsonPath("$.nameOverrides.en").value("My food"));
        rename(admin, id, 1, "Products", "ru").andExpect(status().isOk()).andExpect(jsonPath("$.nameOverrides.ru").value("Products"));
        rename(owner, id, 2, null, "en").andExpect(status().isOk()).andExpect(jsonPath("$.nameOverrides.en").doesNotExist())
            .andExpect(jsonPath("$.nameOverrides.ru").value("Products")).andExpect(jsonPath("$.name").value(original));
        assertFalse(template.getGroupNameOverrides().containsKey("fi"));
    }

    @Test
    void customCategoryUsesOneNameAcrossAllLanguages() throws Exception {
        long id = create("Custom");
        rename(owner, id, 0, "Shared name", "fr").andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Shared name"))
            .andExpect(jsonPath("$.nameOverrides").isEmpty()).andExpect(jsonPath("$.defaultKey").isEmpty());
        assertEquals(EntryType.EXPENSE, categoryRepository.findById(id).orElseThrow().getType());
    }

    @Test
    void aUsedCategoryCannotBeDeleted() throws Exception {
        long id = create("Used"); finance.createEntry(group.getId(), UUID.randomUUID(), expense(id, null, UUID.randomUUID()), member);
        deleteCategory(id, 0).andExpect(status().isConflict()); assertTrue(categoryRepository.existsById(id));
    }

    @Test
    void staleDeletionPreservesCategoryRename() throws Exception {
        long id = create("Before"); rename(owner, id, 0, "After", null).andExpect(status().isOk());
        deleteCategory(id, 0).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(false))
            .andExpect(jsonPath("$.serverVersion.name").value("After"));
    }

    @Test
    void renameAfterDeletionRestoresIdentityAppearanceAndGroupOwnership() throws Exception {
        long id = create("Before"); Category original = categoryRepository.findById(id).orElseThrow(); UUID syncId = original.getSyncId();
        deleteCategory(id, 0).andExpect(status().isOk());
        rename(admin, id, 0, "Restored", null).andExpect(status().isOk()).andExpect(jsonPath("$.id").value((int)id))
            .andExpect(jsonPath("$.syncId").value(syncId.toString())).andExpect(jsonPath("$.color").value("#AABBCC"));
        Category restored = categoryRepository.findById(id).orElseThrow();
        assertNull(restored.getUser()); assertEquals(group.getId(), restored.getGroup().getId()); assertTrue(restored.getVersion() > 0);
    }

    @Test
    void appearanceEditRestoresDeletedCategoryAndPreservesItsName() throws Exception {
        long id = create("Before"); deleteCategory(id, 0).andExpect(status().isOk());
        send(admin, put(root() + "/owned-categories/" + id + "/appearance/commands/" + UUID.randomUUID()), new Appearance(0L, "#112233", "flower"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Before")).andExpect(jsonPath("$.color").value("#112233"));
    }

    @Test
    void conflictingRenameAgainstNewerDeletedVersionReturnsSavedState() throws Exception {
        long id = create("Before"); rename(owner, id, 0, "Server", null).andExpect(status().isOk()); deleteCategory(id, 1).andExpect(status().isOk());
        rename(admin, id, 0, "Local", null).andExpect(status().isConflict()).andExpect(jsonPath("$.serverDeleted").value(true))
            .andExpect(jsonPath("$.serverVersion.name").value("Server")); assertFalse(categoryRepository.existsById(id));
    }

    @Test
    void sharedAccountAppearanceIsVisibleToMembersAndProtectedFromTheirEdits() throws Exception {
        Appearance request = new Appearance(0L, "#112233", "bank");
        String path = root() + "/owned-accounts/" + account.getAccount_id() + "/appearance/commands/";
        send(member, put(path + UUID.randomUUID()), request).andExpect(status().isForbidden());
        send(admin, put(path + UUID.randomUUID()), request).andExpect(status().isOk()).andExpect(jsonPath("$.color").value("#112233"));
        mockMvc.perform(get(root() + "/owned-accounts").with(user(member.getUsername()))).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].color").value("#112233")).andExpect(jsonPath("$[0].iconKey").value("bank"));
    }

    @Test
    void accountEditAfterDeletionRestoresSavedBalanceAndUsesTheOldIdentity() throws Exception {
        Long id = account.getAccount_id(); UUID syncId = account.getSyncId(); deleteAccount(0).andExpect(status().isOk());
        send(admin, put(root() + "/owned-accounts/" + id + "/commands/" + UUID.randomUUID()),
            new AccountWrite(syncId, 0L, "Restored", null, "EUR", "Updated", "bank"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id.intValue())).andExpect(jsonPath("$.balance").value(100));
        deleteAccount(0).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(false));
    }

    @Test
    void deletedArchivedAccountCanBeExplicitlyRestoredAndUnarchivedByAManager() throws Exception {
        Long id = account.getAccount_id();
        finance.archiveAccount(group.getId(), id, UUID.randomUUID(), new ArchiveWrite(0L, true), owner);
        long version = account.getVersion(); deleteAccount(version).andExpect(status().isOk());
        send(admin, post(root() + "/owned-accounts/" + id + "/archive/commands/" + UUID.randomUUID()), new ArchiveWrite(version, false))
            .andExpect(status().isOk()).andExpect(jsonPath("$.archivedAt").isEmpty());
    }

    @Test
    void versionsProtectNameAndAppearanceTogether() throws Exception {
        long id = create("Before"); rename(owner, id, 0, "After", null).andExpect(status().isOk());
        send(admin, put(root() + "/owned-categories/" + id + "/appearance/commands/" + UUID.randomUUID()), new Appearance(0L, "#112233", "bank"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.serverVersion.name").value("After"));
    }

    @Test
    void metadataDoesNotFreezeOpeningBalanceOrPreventDeletionOfANeverUsedGroup() throws Exception {
        Long id = account.getAccount_id();
        send(admin, put(root() + "/owned-accounts/" + id + "/appearance/commands/" + UUID.randomUUID()), new Appearance(0L, "#112233", "bank"))
            .andExpect(status().isOk());
        send(admin, put(root() + "/owned-accounts/" + id + "/commands/" + UUID.randomUUID()),
            new AccountWrite(null, 1L, "Changed", new BigDecimal("25"), "USD", "", "bank")).andExpect(status().isOk());
        mockMvc.perform(get(root() + "/financial-history").with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mockMvc.perform(get(root() + "/metadata-history").with(user(member.getUsername()))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2));
        mockMvc.perform(delete(root()).with(user(owner.getUsername())).with(csrf())).andExpect(status().isNoContent());
        assertEquals(0, journal.count());
    }

    @Test
    void invalidNamesLanguagesAndAppearanceAreRejected() throws Exception {
        rename(owner, template.getCategory_id(), 0, "Localized", null).andExpect(status().isBadRequest());
        long id = create("Custom"); rename(owner, id, 0, " ", null).andExpect(status().isBadRequest());
        send(owner, put(root() + "/owned-accounts/" + account.getAccount_id() + "/commands/" + UUID.randomUUID()),
            new AccountWrite(null, 0L, "Cash", null, "EUR", "", "bad icon")).andExpect(status().isBadRequest());
        send(owner, put(root() + "/owned-categories/" + id + "/appearance/commands/" + UUID.randomUUID()), new Appearance(0L, "red", "cart"))
            .andExpect(status().isBadRequest());
        send(owner, put(root() + "/owned-categories/" + id + "/appearance/commands/" + UUID.randomUUID()), new Appearance(0L, "#112233", "<svg>"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void alreadyDeletedCategoryIsAcknowledgedAndItsSyncIdCannotBeReused() throws Exception {
        long id = create("Custom"); UUID syncId = categoryRepository.findById(id).orElseThrow().getSyncId();
        deleteCategory(id, 0).andExpect(status().isOk()); deleteCategory(id, 0).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true));
        send(owner, post(root() + "/owned-categories/commands/" + UUID.randomUUID()), new CategoryCreate(syncId, "Again", EntryType.EXPENSE, null, null))
            .andExpect(status().isConflict());
    }

    @Test
    void privateAndOtherGroupCategoriesCannotBeChangedThroughThisGroup() throws Exception {
        Category personal = categoryRepository.saveAndFlush(new Category("Private", EntryType.EXPENSE, owner));
        rename(owner, personal.getCategory_id(), 0, "Wrong", null).andExpect(status().isForbidden());
        BudgetGroup other = groupRepository.saveAndFlush(new BudgetGroup("Other", owner));
        Category foreign = categoryRepository.saveAndFlush(Category.forGroup("Foreign", EntryType.EXPENSE, other, null));
        rename(owner, foreign.getCategory_id(), 0, "Wrong", null).andExpect(status().isForbidden());
    }

    @Test
    void dependencyRecoveryKeepsCategoryNamesColorsAndIcons() throws Exception {
        long id = template.getCategory_id(); rename(owner, id, 0, "My food", "en").andExpect(status().isOk());
        send(owner, put(root() + "/owned-categories/" + id + "/appearance/commands/" + UUID.randomUUID()), new Appearance(1L, "#112233", "flower")).andExpect(status().isOk());
        var created = json.readTree(finance.createEntry(group.getId(), UUID.randomUUID(), expense(id, null, UUID.randomUUID()), member).responseBody());
        long entryId = created.path("operation").path("id").longValue();
        finance.deleteEntry(group.getId(), entryId, UUID.randomUUID(), new DeleteWrite(0L), member);
        deleteCategory(id, 2).andExpect(status().isOk());
        finance.updateEntry(group.getId(), entryId, UUID.randomUUID(), expense(id, 0L, null), member);
        Category restored = categoryRepository.findById(id).orElseThrow();
        assertEquals("My food", restored.getGroupNameOverrides().get("en")); assertEquals("#112233", restored.getGroupColor()); assertEquals("flower", restored.getGroupIconKey());
        mockMvc.perform(get(root() + "/metadata-history").with(user(member.getUsername())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].action").value("CATEGORY_RESTORE"))
            .andExpect(jsonPath("$.content[0].actorUsername").value(member.getUsername()));
    }

    @Test
    void metadataHistoryRequiresMembershipAndWritesRequireCsrf() throws Exception {
        create("Custom");
        mockMvc.perform(get(root() + "/metadata-history").with(user(outsider.getUsername()))).andExpect(status().isForbidden());
        mockMvc.perform(post(root() + "/owned-categories/commands/" + UUID.randomUUID()).with(user(owner.getUsername()))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(new CategoryCreate(UUID.randomUUID(), "No csrf", EntryType.EXPENSE, null, null))))
            .andExpect(status().isForbidden());
    }
}
