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
class PostgresCrossBudgetMigrationTest {
    @Autowired private DataSource dataSource;
    @Test void upgradeKeepsLegacyPrivatePayloadsAndReceiptsStable() throws Exception {
        String schema="upgrade_cross_"+UUID.randomUUID().toString().replace("-","");
        try(Connection connection=dataSource.getConnection()) {
            connection.createStatement().execute("CREATE SCHEMA "+schema);
            try {
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("32").load().migrate();
                connection.setSchema(schema); var jdbc=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
                Long user=jdbc.queryForObject("INSERT INTO users(username,password) VALUES ('owner','unused') RETURNING id",Long.class);
                Long account=jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Personal',123,?,0) RETURNING account_id",Long.class,user);
                Long category=jdbc.queryForObject("INSERT INTO category(name,type,user_id) VALUES ('Food','EXPENSE',?) RETURNING category_id",Long.class,user);
                jdbc.update("INSERT INTO entry(title,type,amount,date_time,account_id,category_id,user_id,version) VALUES ('Existing','EXPENSE',10,LOCALTIMESTAMP,?,?,?,0)",account,category,user);
                jdbc.update("INSERT INTO sync_command(user_id,command_id,operation,request_hash,response_status,response_body) VALUES (?,?,'CREATE_ENTRY',?,201,'{\"id\":1}')",user,UUID.randomUUID(),"a".repeat(64));
                Long second=jdbc.queryForObject("INSERT INTO account(name,amount,user_id,version) VALUES ('Second',100,?,0) RETURNING account_id",Long.class,user);
                jdbc.update("INSERT INTO transfer(from_account_id,to_account_id,amount,target_amount,source_currency_code,target_currency_code,date_time,version) VALUES (?,?,10,10,'EUR','EUR',LOCALTIMESTAMP,0)",account,second);
                var origins=jdbc.queryForList("SELECT * FROM personal_event_origin ORDER BY entity_type,sync_id");
                var events=jdbc.queryForList("SELECT id,entity_type,sync_id,kind,occurred_at,received_at,actor_id,before_state,after_state FROM personal_event ORDER BY id");
                var receipts=jdbc.queryForList("SELECT * FROM sync_command");
                var payloads=jdbc.queryForList("SELECT * FROM sync_personal_entity ORDER BY entity_type,sync_id");
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();
                assertEquals(origins,jdbc.queryForList("SELECT * FROM personal_event_origin ORDER BY entity_type,sync_id"));
                assertEquals(events,jdbc.queryForList("SELECT id,entity_type,sync_id,kind,occurred_at,received_at,actor_id,before_state,after_state FROM personal_event ORDER BY id"));
                assertEquals(receipts,jdbc.queryForList("SELECT * FROM sync_command"));
                assertEquals(payloads,jdbc.queryForList("SELECT * FROM sync_personal_entity ORDER BY entity_type,sync_id"));
            } finally { connection.setSchema("public"); connection.createStatement().execute("DROP SCHEMA "+schema+" CASCADE"); }
        }
    }
}
