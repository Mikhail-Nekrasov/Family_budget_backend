package fi.haagahelia.accounting.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

class AppStoreVerificationConfigurationTest {
    private final AppStoreVerificationConfiguration config =
        new AppStoreVerificationConfiguration(new DefaultResourceLoader());

    @Test
    void readsIdenticalBytesFromConfigVarOrMountedFile(@TempDir Path directory) throws Exception {
        byte[] content = {0, 10, 42, -1};
        Path file = Files.write(directory.resolve("material"), content);
        try (var fromFile = config.openMaterial(file.toUri().toString(), "", "certificate");
                var fromBase64 = config.openMaterial("", Base64.getEncoder().encodeToString(content), "certificate")) {
            assertArrayEquals(content, fromFile.readAllBytes());
            assertArrayEquals(content, fromBase64.readAllBytes());
        }
    }

    @Test
    void rejectsMissingAmbiguousAndMalformedSources() {
        assertThrows(IllegalArgumentException.class, () -> config.openMaterial("", "", "private key"));
        assertThrows(IllegalArgumentException.class, () -> config.openMaterial("file:/key", "YWJj", "private key"));
        assertThrows(IllegalArgumentException.class, () -> config.openMaterial("", "not base64", "private key"));
    }
}
