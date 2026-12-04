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
class PostgresOperationPermissionsMigrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void upgradeKeepsHistoricalAuthorsUnknownAndPreservesPersonalSyncPayloads() throws Exception {
        String schema = "upgrade_permissions_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("25").load().migrate();
                connection.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                Long user = jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id", Long.class);
                Long account = jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Cash',100,?,0) RETURNING account_id", Long.class, user);
                Long destination = jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Bank',100,?,0) RETURNING account_id", Long.class, user);
                Long category = jdbc.queryForObject("INSERT INTO category(name,type,user_id) VALUES ('Food','EXPENSE',?) RETURNING category_id", Long.class, user);
                Long entry = jdbc.queryForObject("""
                    INSERT INTO entry(title,type,amount,date_time,account_id,category_id,user_id)
                    VALUES ('Old expense','EXPENSE',1,LOCALTIMESTAMP,?,?,?) RETURNING id
                    """, Long.class, account, category, user);
                Long transfer = jdbc.queryForObject("""
                    INSERT INTO transfer(from_account_id,to_account_id,amount,target_amount,
                        source_currency_code,target_currency_code,date_time)
                    VALUES (?,?,1,1,'EUR','EUR',LOCALTIMESTAMP) RETURNING id
                    """, Long.class, account, destination);
                var entryBefore = jdbc.queryForMap("SELECT * FROM entry WHERE id=?", entry);
                var transferBefore = jdbc.queryForMap("SELECT * FROM transfer WHERE id=?", transfer);
                var syncBefore = jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user);

                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("26").load().migrate();

                for (String table : new String[]{"entry", "transfer"}) {
                    Long id = table.equals("entry") ? entry : transfer;
                    var after = jdbc.queryForMap("SELECT * FROM " + table + " WHERE id=?", id);
                    assertNull(after.remove("created_by"));
                    assertNull(after.remove("recorded_at"));
                    assertEquals(table.equals("entry") ? entryBefore : transferBefore, after);
                    assertThrows(DataIntegrityViolationException.class,
                        () -> jdbc.update("UPDATE " + table + " SET created_by=? WHERE id=?", user, id));
                    assertThrows(DataIntegrityViolationException.class,
                        () -> jdbc.update("UPDATE " + table + " SET recorded_at=clock_timestamp() WHERE id=?", id));
                }
                assertEquals(syncBefore, jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user));
                Long group = jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Group',?,LOCALTIMESTAMP) RETURNING id", Long.class, user);
                Long membership = jdbc.queryForObject("INSERT INTO group_membership(group_id,user_id,joined_at) VALUES (?,?,LOCALTIMESTAMP) RETURNING id", Long.class, group, user);
                jdbc.update("INSERT INTO group_account_operation_permission(membership_id,account_id,own_operations,other_operations) VALUES (?,?,true,false)", membership, account);
                jdbc.update("DELETE FROM group_membership WHERE id=?", membership);
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM group_account_operation_permission", Integer.class));
            } finally {
                connection.setSchema("public");
                connection.createStatement().execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
