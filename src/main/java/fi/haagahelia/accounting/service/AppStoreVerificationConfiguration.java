package fi.haagahelia.accounting.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

import com.apple.itunes.storekit.model.Environment;
import com.apple.itunes.storekit.client.AppStoreServerAPIClient;
import com.apple.itunes.storekit.verification.SignedDataVerifier;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "budget.app-store.verification-enabled", havingValue = "true")
class AppStoreVerificationConfiguration {
    private final ResourceLoader resources;

    AppStoreVerificationConfiguration(ResourceLoader resources) {
        this.resources = resources;
    }

    @Bean
    @ConditionalOnProperty(name = "budget.app-store.status-refresh-enabled", havingValue = "true")
    AppStoreServerAPIClient appStoreServerClient(
            @Value("${budget.app-store.private-key:}") String privateKey,
            @Value("${budget.app-store.private-key-base64:}") String privateKeyBase64,
            @Value("${budget.app-store.key-id}") String keyId,
            @Value("${budget.app-store.issuer-id}") String issuerId,
            @Value("${budget.app-store.bundle-id}") String bundleId,
            @Value("${budget.app-store.environment}") Environment environment) throws IOException {
        if (keyId.isBlank() || issuerId.isBlank()) {
            throw new IllegalArgumentException("App Store status refresh requires a key ID and issuer ID");
        }
        try (InputStream input = openMaterial(privateKey, privateKeyBase64, "private key")) {
            String key = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            return new AppStoreServerAPIClient(key, keyId, issuerId, bundleId, environment);
        }
    }

    @Bean
    SignedDataVerifier appStoreSignedDataVerifier(
            @Value("${budget.app-store.bundle-id}") String bundleId,
            @Value("${budget.app-store.app-apple-id:#{null}}") Long appAppleId,
            @Value("${budget.app-store.environment}") Environment environment,
            @Value("${budget.app-store.root-certificate:}") String rootCertificate,
            @Value("${budget.app-store.root-certificate-base64:}") String rootCertificateBase64,
            @Value("${budget.app-store.group-product-id:}") String productId) throws IOException {
        if (bundleId.isBlank() || (environment != Environment.PRODUCTION && environment != Environment.SANDBOX)) {
            throw new IllegalArgumentException("App Store verification requires a bundle ID and PRODUCTION or SANDBOX");
        }
        if (productId.isBlank() || (environment == Environment.PRODUCTION && (appAppleId == null || appAppleId <= 0))) {
            throw new IllegalArgumentException("App Store verification requires a product ID and a numeric Apple app ID in production");
        }
        try (InputStream root = openMaterial(rootCertificate, rootCertificateBase64, "root certificate")) {
            return new SignedDataVerifier(Set.of(root), bundleId, appAppleId, environment, true);
        }
    }

    InputStream openMaterial(String location, String base64, String name) throws IOException {
        if (location.isBlank() == base64.isBlank()) {
            throw new IllegalArgumentException("Configure exactly one App Store " + name + " source");
        }
        if (base64.isBlank()) {
            return resources.getResource(location).getInputStream();
        }
        try {
            return new ByteArrayInputStream(Base64.getDecoder().decode(base64.strip()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Base64 for App Store " + name);
        }
    }
}
