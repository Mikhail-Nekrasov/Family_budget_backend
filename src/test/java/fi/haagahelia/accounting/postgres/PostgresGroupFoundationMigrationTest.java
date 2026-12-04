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

import fi.haagahelia.accounting.model.DefaultCategoryTemplates;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresGroupFoundationMigrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void upgradingVersion24PreservesPersonalDataAndSeedsExistingGroups() throws Exception {
        String schema = "upgrade_groups_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA " + schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .target("24").load().migrate();
                connection.setSchema(schema);
                var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                Long user = jdbc.queryForObject("""
                    INSERT INTO users(username, password) VALUES ('migration_owner', 'unused') RETURNING id
                    """, Long.class);
                Long account = jdbc.queryForObject("""
                    INSERT INTO account(name, amount, description, user_id, version)
                    VALUES ('Personal cash', 123.45, 'Keep me', ?, 7) RETURNING account_id
                    """, Long.class, user);
                Long category = jdbc.queryForObject("""
                    INSERT INTO category(name, type, user_id, default_key)
                    VALUES ('My food', 'EXPENSE', ?, 'groceries') RETURNING category_id
                    """, Long.class, user);
                jdbc.update("""
                    INSERT INTO entry(title, type, amount, date_time, account_id, category_id, user_id)
                    VALUES ('Existing expense', 'EXPENSE', 12.34, LOCALTIMESTAMP, ?, ?, ?)
                    """, account, category, user);
                Long group = jdbc.queryForObject("""
                    INSERT INTO budget_group(name, owner_id, created_at)
                    VALUES ('Existing family', ?, LOCALTIMESTAMP) RETURNING id
                    """, Long.class, user);
                jdbc.update("INSERT INTO group_membership(group_id, user_id, joined_at) VALUES (?, ?, LOCALTIMESTAMP)", group, user);
                jdbc.update("INSERT INTO group_account_access(group_id, account_id, permission, created_at) VALUES (?, ?, 'READ', LOCALTIMESTAMP)", group, account);
                var personalBefore = jdbc.queryForList("""
                    SELECT entity_type, sync_id::text, payload::text
                    FROM sync_personal_entity WHERE user_id = ? ORDER BY entity_type, sync_id
                    """, user);
                var accountBefore = jdbc.queryForMap("SELECT * FROM account WHERE account_id = ?", account);
                var categoryBefore = jdbc.queryForMap("SELECT * FROM category WHERE category_id = ?", category);

                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("25").load().migrate();

                assertEquals(personalBefore, jdbc.queryForList("""
                    SELECT entity_type, sync_id::text, payload::text
                    FROM sync_personal_entity WHERE user_id = ? ORDER BY entity_type, sync_id
                    """, user));
                var accountAfter = jdbc.queryForMap("SELECT * FROM account WHERE account_id = ?", account);
                assertNull(accountAfter.remove("group_id"));
                assertEquals(accountBefore, accountAfter);
                var categoryAfter = jdbc.queryForMap("SELECT * FROM category WHERE category_id = ?", category);
                assertNull(categoryAfter.remove("group_id"));
                assertEquals(categoryBefore, categoryAfter);
                assertEquals("MEMBER", jdbc.queryForObject("SELECT member_role FROM group_membership WHERE group_id = ?", String.class, group));
                assertEquals(user, jdbc.queryForObject("SELECT owner_id FROM budget_group WHERE id = ?", Long.class, group));
                assertEquals(DefaultCategoryTemplates.ALL.size(), jdbc.queryForObject("SELECT count(*) FROM category WHERE group_id = ?", Integer.class, group));
                for (var template : DefaultCategoryTemplates.ALL) {
                    var record = jdbc.queryForMap("SELECT name, type, user_id FROM category WHERE group_id = ? AND default_key = ?", group, template.key());
                    assertEquals(template.name(), record.get("name"));
                    assertEquals(template.type().name(), record.get("type"));
                    assertNull(record.get("user_id"));
                }
                assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM group_account_access WHERE group_id = ? AND account_id = ?", Integer.class, group, account));
            } finally {
                connection.setSchema("public");
                connection.createStatement().execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
