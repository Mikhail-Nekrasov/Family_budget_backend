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
class PostgresPersonalSharingMigrationTest {
    @Autowired private DataSource dataSource;
    @Test void upgradeDoesNotInventCreationTimesOrDiscloseUnboundedLegacyHistory() throws Exception {
        String schema="upgrade_sharing_"+UUID.randomUUID().toString().replace("-","");
        try(Connection connection=dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA "+schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("29").load().migrate();
                connection.setSchema(schema); var jdbc=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
                Long user=jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id",Long.class);
                Long account=jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Personal',123,?,0) RETURNING account_id",Long.class,user);
                Long category=jdbc.queryForObject("INSERT INTO category(name,type,user_id) VALUES ('Food','EXPENSE',?) RETURNING category_id",Long.class,user);
                Long group=jdbc.queryForObject("INSERT INTO budget_group(name,owner_id,created_at) VALUES ('Shared',?,LOCALTIMESTAMP) RETURNING id",Long.class,user);
                jdbc.update("INSERT INTO group_membership(group_id,user_id,joined_at) VALUES (?,?,LOCALTIMESTAMP)",group,user);
                jdbc.update("INSERT INTO group_account_access(group_id,account_id,permission,created_at) VALUES (?,?,'READ',LOCALTIMESTAMP)",group,account);
                jdbc.update("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,user_id,version) VALUES ('Historical','EXPENSE',10,LOCALTIMESTAMP,?,?,?,0)",account,category,user);
                var before=jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id",user);
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();
                assertEquals(before,jdbc.queryForList("SELECT entity_type,sync_id::text,payload::text FROM sync_personal_entity WHERE user_id=? ORDER BY entity_type,sync_id",user));
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM personal_share",Integer.class));
                assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM group_disclosed_operation",Integer.class));
                assertNull(jdbc.queryForObject("SELECT created_at FROM personal_event_origin WHERE entity_type='ENTRY'",java.sql.Timestamp.class));
                Long share=jdbc.queryForObject("SELECT id FROM personal_share",Long.class);
                jdbc.queryForObject("SELECT reveal_personal_share(?)",Object.class,share);
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM group_disclosed_operation",Integer.class));
                assertEquals(123,jdbc.queryForObject("SELECT amount::int FROM account WHERE account_id=?",Integer.class,account));
            } finally { connection.setSchema("public"); connection.createStatement().execute("DROP SCHEMA "+schema+" CASCADE"); }
        }
    }
}
