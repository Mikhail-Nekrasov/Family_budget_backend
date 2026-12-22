package fi.haagahelia.accounting.service;

import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AuthLimits {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    public AuthLimits(JdbcTemplate db, PlatformTransactionManager manager) {
        this.db=db;
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    private <T> T locked(String key, Supplier<T> work) {
        String bucket=MobileRefreshTokenService.hash(key);
        for (int retry=0;;retry++) {
            try {
                return tx.execute(status -> {
                    if (db.queryForList("select bucket from auth_limit where bucket=? for update",bucket).isEmpty())
                        db.update("insert into auth_limit values(?,0,0,?)",bucket,System.currentTimeMillis());
                    return work.get();
                });
            } catch (org.springframework.dao.DuplicateKeyException race) {
                if (retry>0) throw race;
            }
        }
    }
    public record Delivery(Runnable release) {
        public void send(Runnable operation) {
            try {
                operation.run();
            } catch (ResponseStatusException failure) {
                if ("Email delivery is unavailable".equals(failure.getReason())) release.run();
                throw failure;
            }
        }
    }

    public Delivery delivery(String address, String purpose) {
        String email = purpose + ":" + address;
        String bucket=MobileRefreshTokenService.hash(email);
        return locked("mail:"+email,()->{
            long now=System.currentTimeMillis();
            if(java.util.concurrent.ThreadLocalRandom.current().nextInt(256)==0)
                db.update("delete from auth_limit where updated_ms<? and until_ms<=?",now-86400000,now);
            db.update("delete from auth_delivery where sent_ms<=?",now-86400000);
            var times=db.queryForList("select sent_ms from auth_delivery where bucket=? order by sent_ms desc",Long.class,bucket);
            if (times.size()>=15 || (!times.isEmpty() && times.get(0)>now-60000)
                    || times.size()>=5 && times.get(4)>now-3600000)
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Wait before requesting another code");
            db.update("insert into auth_delivery values(?,?)",bucket,now);
            // Only release this reservation. A later successful code must retain its cooldown.
            return new Delivery(() -> tx.executeWithoutResult(status ->
                    db.update("delete from auth_delivery where bucket=? and sent_ms=?",bucket,now)));
        });
    }
    public static int delay(int count) {
        return count<5?0:count==5?60:count==6?300:count==7?900:1800;
    }
    public int attempt(String key, boolean failed) {
        String bucket=MobileRefreshTokenService.hash(key);
        return locked(key,()->{
            long now=System.currentTimeMillis();
            if(java.util.concurrent.ThreadLocalRandom.current().nextInt(256)==0)
                db.update("delete from auth_limit where updated_ms<? and until_ms<=?",now-86400000,now);
            long[] row=db.queryForObject("select attempts,until_ms,updated_ms from auth_limit where bucket=?",
                    (rs,i)->new long[]{rs.getInt(1),rs.getLong(2),rs.getLong(3)},bucket);
            if(row[1]>now) return (int)((row[1]-now+999)/1000);
            boolean ip=key.startsWith("ip:");
            int n=(int)(now-row[2]>(ip?60000:3600000)?0:row[0])+(failed?1:0);
            int seconds=ip?(n>=60?60:0):delay(n);
            if(failed) db.update("update auth_limit set attempts=?,until_ms=?,updated_ms=? where bucket=?",
                    n,now+seconds*1000L,now,bucket);
            return seconds;
        });
    }
    public void success(String username) {
        tx.executeWithoutResult(status -> db.update("delete from auth_limit where bucket=?",
                MobileRefreshTokenService.hash("user:"+username)));
    }
}
