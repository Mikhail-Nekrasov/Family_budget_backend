package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Connection;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresGroupFinanceMigrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void upgradePreservesPrivateRowsIsolatesGroupDataAndProtectsHistory() throws Exception {
        String schema = "upgrade_finance_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("26").load().migrate();
                connection.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                Long user = jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id", Long.class);
                Long account = jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Personal',100,?,0) RETURNING account_id", Long.class, user);
                Long category = jdbc.queryForObject("INSERT INTO category(name,type,user_id) VALUES ('Food','EXPENSE',?) RETURNING category_id", Long.class, user);
                Long entry = jdbc.queryForObject("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,user_id) VALUES ('Private','EXPENSE',1,LOCALTIMESTAMP,?,?,?) RETURNING id", Long.class, account, category, user);
                var accountBefore = jdbc.queryForMap("SELECT * FROM account WHERE account_id=?", account);
                var rowBefore = jdbc.queryForMap("SELECT * FROM entry WHERE id=?", entry);
                var payloadBefore = jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user);

                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("27").load().migrate();

                var accountAfter = jdbc.queryForMap("SELECT * FROM account WHERE account_id=?", account);
                assertNull(accountAfter.remove("opening_balance")); assertEquals(accountBefore, accountAfter);
                var rowAfter = jdbc.queryForMap("SELECT * FROM entry WHERE id=?", entry);
                assertNull(rowAfter.remove("group_id")); assertEquals(rowBefore, rowAfter);
                Long group = jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Group',?,LOCALTIMESTAMP) RETURNING id", Long.class, user);
                Long owned = jdbc.queryForObject("INSERT INTO account(name,amount,group_id,version) VALUES ('Communal',100,?,0) RETURNING account_id", Long.class, group);
                Long second = jdbc.queryForObject("INSERT INTO account(name,amount,group_id,version) VALUES ('Second',100,?,0) RETURNING account_id", Long.class, group);
                Long groupCategory = jdbc.queryForObject("INSERT INTO category(name,type,group_id) VALUES ('Group food','EXPENSE',?) RETURNING category_id", Long.class, group);
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,user_id) VALUES ('Invalid','EXPENSE',1,LOCALTIMESTAMP,?,?,?)", owned, groupCategory, user));
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,group_id) VALUES ('Invalid','EXPENSE',1,LOCALTIMESTAMP,?,?,?)", account, category, group));
                UUID syncId = UUID.randomUUID();
                Long groupEntry = jdbc.queryForObject("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,group_id,sync_id) VALUES ('Group expense','EXPENSE',1,LOCALTIMESTAMP,?,?,?,?) RETURNING id", Long.class, owned, groupCategory, group, syncId);
                jdbc.update("INSERT INTO transfer(from_account_id,to_account_id,amount,target_amount,source_currency_code,target_currency_code,date_time,group_id) VALUES (?,?,1,1,'EUR','EUR',LOCALTIMESTAMP,?)", owned, second, group);
                assertEquals(payloadBefore, jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user));
                Long event = jdbc.queryForObject("INSERT INTO group_audit_event(group_id,actor_id,actor_username,occurred_at,action,entity_id,entity_sync_id,account_id,after_state) VALUES (?,?,'owner',clock_timestamp(),'ENTRY_CREATE',?,?,?,'{}') RETURNING id", Long.class, group, user, groupEntry, syncId, owned);
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE group_audit_event SET actor_username='changed' WHERE id=?", event));
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("DELETE FROM group_audit_event WHERE id=?", event));
                jdbc.update("DELETE FROM entry WHERE group_id=?", group); jdbc.update("DELETE FROM transfer WHERE group_id=?", group);
                jdbc.update("DELETE FROM account WHERE group_id=?", group);
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("DELETE FROM budget_group WHERE id=?", group));
            } finally {
                connection.setSchema("public");
                connection.createStatement().execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
