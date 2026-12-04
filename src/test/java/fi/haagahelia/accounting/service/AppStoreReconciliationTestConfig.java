package fi.haagahelia.accounting.service;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

import com.apple.itunes.storekit.model.Environment;

@TestConfiguration(proxyBeanMethods = false)
public class AppStoreReconciliationTestConfig {
    @Bean
    Runnable reconciliation(JdbcTemplate jdbc, AppStoreSubscriptionStatusService subscriptions) {
        return new AppStoreSubscriptionReconciliation(jdbc, subscriptions, Environment.SANDBOX)::reconcile;
    }
}
