package fi.haagahelia.accounting.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.persistence.EntityManager;

import fi.haagahelia.accounting.api.dto.*;
import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.service.EntryService;
import fi.haagahelia.accounting.service.TransferService;

class OperationAuthorshipIntegrationTest extends AbstractGroupApiIntegrationTest {
    @Autowired private EntryService entries;
    @Autowired private TransferService transfers;
    @Autowired private EntityManager entityManager;

    @Test
    void entryCreationAndEditingKeepAuthorAndCreationTimeIndependentOfOperationDate() {
        Account account = accountRepository.saveAndFlush(new Account("Cash", BigDecimal.TEN, "", owner));
        Category category = categoryRepository.saveAndFlush(new Category("Food", EntryType.EXPENSE, owner));
        LocalDateTime operationDate = LocalDateTime.of(2020, 1, 1, 12, 0);
        var response = entries.createEntryFromRequest(new CreateEntryRequest("Food", EntryType.EXPENSE,
            BigDecimal.ONE, operationDate, "", account.getAccount_id(), category.getCategory_id(), null), owner);
        Entry entry = entryRepository.findById(response.id()).orElseThrow();
        var recordedAt = entry.getRecordedAt();
        assertNotNull(recordedAt);
        assertEquals(owner.getId(), entry.getCreatedBy().getId());
        assertEquals(operationDate, entry.getDateTime());
        assertThrows(IllegalStateException.class, () -> entry.recordCreation(owner));
        entries.updateEntryFromRequest(entry.getId(), new UpdateEntryRequest("Changed", EntryType.EXPENSE,
            new BigDecimal("2"), operationDate.plusDays(2), "Note", account.getAccount_id(), category.getCategory_id()), owner);
        entryRepository.flush();
        entityManager.clear();
        Entry reloaded = entryRepository.findById(response.id()).orElseThrow();
        assertEquals(owner.getId(), reloaded.getCreatedBy().getId());
        assertEquals(recordedAt, reloaded.getRecordedAt());
        assertEquals(owner.getId(), reloaded.getLastEditedBy().getId());
        assertEquals(operationDate.plusDays(2), reloaded.getDateTime());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restoringDeletedEntryPreservesKnownOrUnknownAuthorship(boolean knownAuthor) throws Exception {
        Account account = accountRepository.saveAndFlush(new Account("Cash", new BigDecimal("9"), "", owner));
        Category category = categoryRepository.saveAndFlush(new Category("Food", EntryType.EXPENSE, owner));
        Entry original = new Entry("Original", EntryType.EXPENSE, BigDecimal.ONE,
            LocalDateTime.of(2026, 12, 1, 12, 0), "", category, account, owner);
        if (knownAuthor) original.recordCreation(owner);
        original = entryRepository.saveAndFlush(original);
        UUID syncId = original.getSyncId();
        var recordedAt = original.getRecordedAt();
        entries.deleteEntry(original.getId(), owner);
        entryRepository.flush();
        mockMvc.perform(put("/api/sync/entries/{commandId}", UUID.randomUUID())
                .with(user(owner.getUsername())).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"syncId":"%s","expectedVersion":0,"title":"Restored","type":"EXPENSE",
                     "amount":2,"dateTime":"2026-12-01T12:00:00","description":"",
                     "accountSyncId":"%s","categorySyncId":"%s"}
                    """.formatted(syncId, account.getSyncId(), category.getSyncId())))
            .andExpect(status().isOk());
        entityManager.clear();
        Entry restored = entryRepository.findOwnedBySyncId(syncId, owner).orElseThrow();
        assertEquals(recordedAt, restored.getRecordedAt());
        if (knownAuthor) assertEquals(owner.getId(), restored.getCreatedBy().getId());
        else assertNull(restored.getCreatedBy());
    }

    @Test
    void transferCreationRecordsTheActingUser() {
        Account from = accountRepository.saveAndFlush(new Account("From", BigDecimal.TEN, "", owner));
        Account to = accountRepository.saveAndFlush(new Account("To", BigDecimal.TEN, "", owner));
        assertEquals(TransferService.TransferResult.SUCCESS,
            transfers.executeTransfer(from.getAccount_id(), to.getAccount_id(), BigDecimal.ONE, "Transfer", owner));
        transferRepository.flush();
        entityManager.clear();
        Transfer transfer = transferRepository.findAll().get(0);
        assertEquals(owner.getId(), transfer.getCreatedBy().getId());
        assertNotNull(transfer.getRecordedAt());
        assertThrows(IllegalStateException.class, () -> transfer.recordCreation(owner));
    }
}
