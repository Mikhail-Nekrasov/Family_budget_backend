package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.List;
import fi.haagahelia.accounting.api.SyncBatchController.Batch;
import fi.haagahelia.accounting.api.SyncBatchController.Command;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import fi.haagahelia.accounting.model.Account;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.AccountRepository;
import fi.haagahelia.accounting.repository.UserRepository;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
@Transactional
class SyncBatchIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AccountRepository accountRepository;


    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private tools.jackson.databind.json.JsonMapper mapper;

    @Test
    void appliesEachTransferOnceAcrossBatchAndSingleReplay() throws Exception {
        User owner = saveUser("batch_owner");
        Account cash = saveAccount(owner, "Cash", "EUR", "100");
        Account yen = saveAccount(owner, "Yen", "JPY", "5000");
        var first = new Command(UUID.randomUUID(), "POST transfers",
            transferBody(UUID.randomUUID(), cash, yen, "20", "3000", null));
        var last = new Command(UUID.randomUUID(), "POST transfers",
            transferBody(UUID.randomUUID(), cash, yen, "10", "1500", null));
        String endpoint = "/api/sync/batch";
        send(owner, post(endpoint), mapper.writeValueAsString(new Batch(List.of(first, first))))
            .andExpect(status().isBadRequest());
        send(owner, post(endpoint), mapper.writeValueAsString(new Batch(
            java.util.stream.IntStream.range(0, 101)
                .mapToObj(i -> new Command(UUID.randomUUID(), first.action(), first.body())).toList())))
            .andExpect(status().isBadRequest());
        assertBalance(cash, "100");
        var malformed = new Command(UUID.randomUUID(), "POST transfers", "{");
        String payload = mapper.writeValueAsString(new Batch(List.of(first, malformed, last)));
        for (int attempt = 0; attempt < 2; attempt++) {
            send(owner, post(endpoint), payload)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].commandId").value(first.commandId().toString()))
                .andExpect(jsonPath("$[0].status").value(201))
                .andExpect(jsonPath("$[1].status").value(400))
                .andExpect(jsonPath("$[2].status").value(201))
                .andExpect(jsonPath("$[2].commandId").value(last.commandId().toString()));
            assertBalance(cash, "70");
            assertBalance(yen, "9500");
        }
        send(owner, post("/api/sync/transfers/{commandId}", first.commandId()), first.body())
            .andExpect(status().isCreated());
        assertBalance(cash, "70");
        assertBalance(yen, "9500");
    }

    private User saveUser(String username) {
        User user = new User();
        user.setUsername(username);
        user.setPassword("unused-in-this-test");
        return userRepository.saveAndFlush(user);
    }

    private Account saveAccount(User user, String name, String currency, String balance) {
        Account account = new Account(name, new BigDecimal(balance), "", user);
        account.setCurrencyCode(currency);
        return accountRepository.saveAndFlush(account);
    }

    private ResultActions send(User user, MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.with(user(user.getUsername())).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String transferBody(
            UUID transfer, Account from, Account to, String amount, String credit, Long version) {
        String versionField = version == null ? "" : ",\"expectedVersion\":" + version;
        return """
            {"syncId":"%s","fromAccountSyncId":"%s","toAccountSyncId":"%s",
             "amount":%s,"targetAmount":%s,"description":"Offline transfer",
             "dateTime":"2026-11-16T00:30:00"%s}
            """.formatted(transfer, from.getSyncId(), to.getSyncId(), amount, credit, versionField);
    }

    private void assertBalance(Account account, String expected) {
        assertEquals(0, new BigDecimal(expected).compareTo(jdbc.queryForObject(
            "SELECT amount FROM account WHERE account_id = ?", BigDecimal.class, account.getAccount_id()
        )));
    }

}
