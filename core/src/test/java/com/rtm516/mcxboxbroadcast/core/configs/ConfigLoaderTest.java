package com.rtm516.mcxboxbroadcast.core.configs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ConfigLoaderTest {
    @Test
    void migratesAndPersistsLegacyFriendExpirySettings(@TempDir Path tempDir) throws IOException {
        Path configPath = tempDir.resolve("config.yml");
        Files.writeString(configPath, """
            config-version: 1
            friend-sync:
              should-expire: false
              expire-days: 7
            """);

        var expiry = ConfigLoader.loadConfig(configPath.toFile(), "Standalone").friendSync().expiry();
        assertFalse(expiry.enabled());
        assertEquals(7, expiry.days());

        var friendSync = YamlConfigurationLoader.builder().path(configPath).build().load().node("friend-sync");
        assertFalse(friendSync.hasChild("expire-days"));
        assertEquals(7, friendSync.node("expiry", "days").getInt());
    }
}
