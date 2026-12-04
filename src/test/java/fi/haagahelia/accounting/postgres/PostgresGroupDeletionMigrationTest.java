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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresGroupDeletionMigrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void upgradeBackfillsDeletedFinancialRecordsAndCapturesFutureDependenciesWithoutChangingPrivateData() throws Exception {
        String schema = "upgrade_recovery_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("27").load().migrate();
                connection.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                Long user = jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id", Long.class);
                Long personal = jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Personal',123,?,0) RETURNING account_id", Long.class, user);
                var personalBefore = jdbc.queryForMap("SELECT * FROM account WHERE account_id=?", personal);
                var payloadBefore = jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user);
                Long group = jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Group',?,LOCALTIMESTAMP) RETURNING id", Long.class, user);
                Long account = jdbc.queryForObject("INSERT INTO account(name,amount,group_id,version) VALUES ('Cash',100,?,0) RETURNING account_id", Long.class, group);
                Long member = jdbc.queryForObject("INSERT INTO group_membership(group_id,user_id,joined_at) VALUES (?,?,LOCALTIMESTAMP) RETURNING id", Long.class, group, user);
                jdbc.update("INSERT INTO group_account_operation_permission(membership_id,account_id,own_operations,other_operations) VALUES (?,?,false,true)", member, account);
                UUID entrySync = UUID.randomUUID(); UUID transferSync = UUID.randomUUID();
                String entryState = """
                    {"id":9001,"syncId":"%s","version":1,"title":"Expense","type":"EXPENSE",
                     "amount":20,"dateTime":"2026-12-03T10:00:00","description":"Note","accountId":%d,
                     "accountName":"Cash","currencyCode":"EUR","categoryId":8001,"categoryName":"Food",
                     "createdByUserId":%d,"createdByUsername":"owner","recordedAt":"2026-12-01T10:00:00Z","lastEditedByUserId":%d}
                    """.formatted(entrySync, account, user, user);
                String transferState = """
                    {"id":9002,"syncId":"%s","version":2,"fromAccountId":%d,"toAccountId":8002,
                     "fromAccountName":"Cash","toAccountName":"Yen","amount":10,"targetAmount":2000,
                     "sourceCurrencyCode":"EUR","targetCurrencyCode":"JPY","dateTime":"2026-12-03T10:00:00",
                     "description":"Transfer","createdByUserId":%d,"createdByUsername":"owner","recordedAt":"2026-12-01T10:00:00Z"}
                    """.formatted(transferSync, account, user);
                String insert = "INSERT INTO group_audit_event(group_id,actor_id,actor_username,occurred_at,action,entity_id,entity_sync_id,account_id,before_state) VALUES (?,?,'owner',clock_timestamp(),?,?,?,?,?)";
                jdbc.update(insert, group, user, "ENTRY_DELETE", 9001L, entrySync, account, entryState.replace("\"version\":1", "\"version\":0"));
                jdbc.update(insert, group, user, "ENTRY_DELETE", 9001L, entrySync, account, entryState);
                jdbc.update(insert, group, user, "TRANSFER_DELETE", 9002L, transferSync, account, transferState);
                var historyBefore = jdbc.queryForList("SELECT * FROM group_audit_event ORDER BY id");

                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("28").load().migrate();

                assertEquals(personalBefore, jdbc.queryForMap("SELECT * FROM account WHERE account_id=?", personal));
                assertEquals(payloadBefore, jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user));
                assertEquals(historyBefore, jdbc.queryForList("SELECT * FROM group_audit_event ORDER BY id"));
                assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity", Integer.class));
                assertEquals(1L, jdbc.queryForObject("SELECT version FROM group_deleted_entity WHERE entity_type='ENTRY'", Long.class));
                assertEquals(user.toString(), jdbc.queryForObject("SELECT snapshot->>'created_by' FROM group_deleted_entity WHERE entity_type='ENTRY'", String.class));
                assertEquals("2000", jdbc.queryForObject("SELECT snapshot->>'target_amount' FROM group_deleted_entity WHERE entity_type='TRANSFER'", String.class));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity WHERE entity_type IN ('ACCOUNT','CATEGORY')", Integer.class));
                jdbc.update("DELETE FROM account WHERE account_id=?", account);
                assertEquals("100.00", jdbc.queryForObject("SELECT snapshot->>'amount' FROM group_deleted_entity WHERE entity_type='ACCOUNT'", String.class));
                assertEquals("false", jdbc.queryForObject("SELECT snapshot->'operation_permissions'->0->>'own_operations' FROM group_deleted_entity WHERE entity_type='ACCOUNT'", String.class));
                jdbc.update("DELETE FROM account WHERE account_id=?", personal);
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity WHERE entity_type='ACCOUNT' AND entity_id=?", Integer.class, personal));

                Long emptyGroup = jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Unused',?,LOCALTIMESTAMP) RETURNING id", Long.class, user);
                Long category = jdbc.queryForObject("INSERT INTO category(name,type,group_id) VALUES ('Unused','EXPENSE',?) RETURNING category_id", Long.class, emptyGroup);
                jdbc.update("DELETE FROM budget_group WHERE id=?", emptyGroup);
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity WHERE group_id=?", Integer.class, emptyGroup));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM category WHERE category_id=?", Integer.class, category));
            } finally {
                connection.setSchema("public"); connection.createStatement().execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
