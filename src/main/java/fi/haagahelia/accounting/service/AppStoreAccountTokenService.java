package fi.haagahelia.accounting.service;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AppStoreAccountTokenService {
    private final JdbcTemplate jdbc;

    public AppStoreAccountTokenService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public UUID getOrCreate(Long userId) {
        jdbc.update("""
            INSERT INTO app_store_account_token (user_id, token) VALUES (?, ?)
            ON CONFLICT (user_id) DO NOTHING
            """, userId, UUID.randomUUID());

        return jdbc.queryForObject("""
            SELECT token FROM app_store_account_token WHERE user_id = ?
            """, UUID.class, userId);
    }
}
