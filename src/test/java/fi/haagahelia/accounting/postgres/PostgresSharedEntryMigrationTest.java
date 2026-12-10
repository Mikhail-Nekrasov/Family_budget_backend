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
class PostgresSharedEntryMigrationTest {
    @Autowired private DataSource dataSource;
    @Test void upgradeKeepsOldPrivateDataAndCapturesCompleteSnapshotsOnlyForNewDeletions() throws Exception {
        String schema="upgrade_shared_write_"+UUID.randomUUID().toString().replace("-","");
        try(Connection connection=dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA "+schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("31").load().migrate();
                connection.setSchema(schema); var jdbc=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
                Long user=jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id",Long.class);
                Long account=jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Personal',123,?,0) RETURNING account_id",Long.class,user);
                Long category=jdbc.queryForObject("INSERT INTO category(name,type,user_id) VALUES ('Food','EXPENSE',?) RETURNING category_id",Long.class,user);
                jdbc.update("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,user_id,version) VALUES ('Existing','EXPENSE',10,LOCALTIMESTAMP,?,?,?,0)",account,category,user);
                jdbc.update("INSERT INTO sync_command(user_id,command_id,operation,request_hash,response_status,response_body) VALUES (?,?,'CREATE_ENTRY',?,201,'{\"id\":1}')",user,UUID.randomUUID(),"a".repeat(64));
                UUID oldDeleted=UUID.randomUUID();
                jdbc.update("INSERT INTO sync_tombstone(user_id,entity_type,sync_id,restore_snapshot) VALUES (?,'ENTRY',?,CAST(? AS JSONB))",user,oldDeleted,"{\"version\":3,\"type\":\"EXPENSE\"}");
                var oldTombstone=jdbc.queryForMap("SELECT * FROM sync_tombstone WHERE sync_id=?",oldDeleted);
                var origins=jdbc.queryForList("SELECT * FROM personal_event_origin");
                var events=jdbc.queryForList("SELECT id,entity_type,sync_id,kind,occurred_at,received_at,actor_id,before_state,after_state FROM personal_event");
                var receipts=jdbc.queryForList("SELECT * FROM sync_command");
                var payloads=jdbc.queryForList("SELECT * FROM sync_personal_entity ORDER BY entity_type,sync_id");
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();
                assertEquals(origins,jdbc.queryForList("SELECT * FROM personal_event_origin"));
                assertEquals(events,jdbc.queryForList("SELECT id,entity_type,sync_id,kind,occurred_at,received_at,actor_id,before_state,after_state FROM personal_event"));
                assertEquals(receipts,jdbc.queryForList("SELECT * FROM sync_command"));
                assertEquals(payloads,jdbc.queryForList("SELECT * FROM sync_personal_entity ORDER BY entity_type,sync_id"));
                assertEquals(oldTombstone,jdbc.queryForMap("SELECT * FROM sync_tombstone WHERE sync_id=?",oldDeleted));
                UUID live=jdbc.queryForObject("SELECT sync_id FROM entry WHERE user_id=?",UUID.class,user);
                jdbc.update("INSERT INTO sync_tombstone(user_id,entity_type,sync_id) VALUES (?,'ENTRY',?)",user,live);
                jdbc.update("DELETE FROM entry WHERE sync_id=?",live);
                assertTrue(jdbc.queryForObject("SELECT (restore_snapshot->>'shared_entry_complete')::boolean FROM sync_tombstone WHERE sync_id=?",Boolean.class,live));
                assertEquals("Existing",jdbc.queryForObject("SELECT restore_snapshot->>'title' FROM sync_tombstone WHERE sync_id=?",String.class,live));
                assertEquals(123,jdbc.queryForObject("SELECT amount::int FROM account WHERE account_id=?",Integer.class,account));
            } finally { connection.setSchema("public"); connection.createStatement().execute("DROP SCHEMA "+schema+" CASCADE"); }
        }
    }
}
