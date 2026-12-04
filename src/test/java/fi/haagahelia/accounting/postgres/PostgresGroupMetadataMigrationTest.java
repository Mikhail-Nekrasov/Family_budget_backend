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
class PostgresGroupMetadataMigrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void upgradePreservesPrivateDataAndAllowsOnlyUnusedGroupMetadataHistoryToBeRemoved() throws Exception {
        String schema = "upgrade_metadata_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("28").load().migrate();
                connection.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                Long user = jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id", Long.class);
                Long personal = jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Personal',123,?,0) RETURNING account_id", Long.class, user);
                Long privateCategory = jdbc.queryForObject("INSERT INTO category(name,type,user_id) VALUES ('Food','EXPENSE',?) RETURNING category_id", Long.class, user);
                var accountBefore = jdbc.queryForMap("SELECT * FROM account WHERE account_id=?", personal);
                var categoryBefore = jdbc.queryForMap("SELECT * FROM category WHERE category_id=?", privateCategory);
                var payloadBefore = jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user);
                Long group = jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Used',?,LOCALTIMESTAMP) RETURNING id", Long.class, user);
                UUID accountSync = UUID.randomUUID();
                Long owned = jdbc.queryForObject("INSERT INTO account(name,amount,group_id,version,sync_id) VALUES ('Group cash',100,?,0,?) RETURNING account_id", Long.class, group, accountSync);
                Long groupCategory = jdbc.queryForObject("INSERT INTO category(name,type,group_id,default_key) VALUES ('Food','EXPENSE',?,'groceries') RETURNING category_id", Long.class, group);
                Long deletedCategory = jdbc.queryForObject("INSERT INTO category(name,type,group_id) VALUES ('Deleted','EXPENSE',?) RETURNING category_id", Long.class, group);
                jdbc.update("DELETE FROM category WHERE category_id=?", deletedCategory);
                String deletedBefore = jdbc.queryForObject("SELECT snapshot::text FROM group_deleted_entity WHERE entity_type='CATEGORY' AND entity_id=?", String.class, deletedCategory);
                Long financial = jdbc.queryForObject("INSERT INTO group_audit_event(group_id,actor_id,actor_username,occurred_at,action,entity_id,entity_sync_id,account_id,before_state,after_state) VALUES (?,?,'owner',clock_timestamp(),'BALANCE_ADJUST',?,?,?,'{}','{}') RETURNING id", Long.class, group, user, owned, accountSync, owned);
                var eventBefore = jdbc.queryForMap("SELECT * FROM group_audit_event WHERE id=?", financial);

                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();

                var accountAfter = jdbc.queryForMap("SELECT * FROM account WHERE account_id=?", personal);
                assertNull(accountAfter.remove("group_color")); assertEquals(accountBefore, accountAfter);
                var categoryAfter = jdbc.queryForMap("SELECT * FROM category WHERE category_id=?", privateCategory);
                assertNull(categoryAfter.remove("group_color")); assertNull(categoryAfter.remove("group_icon_key")); assertNull(categoryAfter.remove("group_name_overrides"));
                assertEquals(categoryBefore, categoryAfter);
                assertEquals(payloadBefore, jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id", user));
                assertEquals("{}", jdbc.queryForObject("SELECT group_name_overrides FROM category WHERE category_id=?", String.class, groupCategory));
                assertEquals(deletedBefore, jdbc.queryForObject("SELECT snapshot::text FROM group_deleted_entity WHERE entity_type='CATEGORY' AND entity_id=?", String.class, deletedCategory));
                var eventAfter = jdbc.queryForMap("SELECT * FROM group_audit_event WHERE id=?", financial);
                assertEquals(Boolean.TRUE, eventAfter.remove("financial")); assertEquals(eventBefore, eventAfter);
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE group_audit_event SET financial=false WHERE id=?", financial));
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("DELETE FROM budget_group WHERE id=?", group));
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE category SET group_color='#112233' WHERE category_id=?", privateCategory));
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE category SET group_name_overrides='[]' WHERE category_id=?", groupCategory));

                Long unused = jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Unused',?,LOCALTIMESTAMP) RETURNING id", Long.class, user);
                Long unusedCategory = jdbc.queryForObject("INSERT INTO category(name,type,group_id) VALUES ('Unused','EXPENSE',?) RETURNING category_id", Long.class, unused);
                Long metadata = jdbc.queryForObject("INSERT INTO group_audit_event(group_id,actor_id,actor_username,occurred_at,action,entity_id,entity_sync_id,financial,before_state,after_state) VALUES (?,?,'owner',clock_timestamp(),'CATEGORY_RENAME',?,?,false,'{}','{}') RETURNING id", Long.class, unused, user, unusedCategory, UUID.randomUUID());
                assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("DELETE FROM group_audit_event WHERE id=?", metadata));
                jdbc.update("DELETE FROM budget_group WHERE id=?", unused);
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM group_audit_event WHERE group_id=?", Integer.class, unused));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM group_deleted_entity WHERE group_id=?", Integer.class, unused));
            } finally {
                connection.setSchema("public"); connection.createStatement().execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
