package com.rtm516.mcxboxbroadcast.core.configs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {
    @Test
    void migratesAndPersistsLegacyFriendExpirySettings(@TempDir Path tempDir) throws IOException {
        Path configPath = tempDir.resolve("config.yml");
        Files.writeString(configPath, """
            # Operator header
            config-version: 1
            friend-sync:
              # Keep manually approved friends
              should-expire: false
              expire-days: 7 # Review after a week
              expire-check: 275
              deployment-notes:
                # Retain this nested comment
                tags: [test, local]
            deployment-label: 'spare # literal' # Label note
            # End of operator settings
            """);

        var expiry = ConfigLoader.loadConfig(configPath.toFile(), "Standalone").friendSync().expiry();
        assertFalse(expiry.enabled());
        assertEquals(7, expiry.days());
        assertEquals(275, expiry.check());

        var node = YamlConfigurationLoader.builder().path(configPath).build().load();
        var friendSync = node.node("friend-sync");
        assertFalse(friendSync.hasChild("expire-days"));
        assertFalse(friendSync.hasChild("should-expire"));
        assertFalse(friendSync.hasChild("expire-check"));
        assertEquals(7, friendSync.node("expiry", "days").getInt());
        assertEquals("spare # literal", node.node("deployment-label").getString());
        assertEquals(2, friendSync.node("deployment-notes", "tags").childrenList().size());
        String saved = Files.readString(configPath);
        for (String comment : new String[] {"Operator header", "Keep manually approved friends",
                "Review after a week", "Retain this nested comment", "Label note", "End of operator settings"}) {
            assertTrue(saved.contains(comment), comment);
        }
    }

    @Test
    void migratesStandaloneEndpointAndKeepsJvmOverridesOutOfYaml(@TempDir Path directory) throws IOException {
        Path path = directory.resolve("config.yml");
        Files.writeString(path, """
            config-version: 6
            session:
              web-query-fallback: true
              session-info:
                ip: 127.0.0.2
                # Private signaling service
                port: 24444
                local-key: custom
            """);
        String remotePort = "mcxboxbroadcast.remote.port";
        String remoteAddress = "mcxboxbroadcast.remote.address";
        String originalPort = System.setProperty(remotePort, "443");
        String originalAddress = System.setProperty(remoteAddress, "localhost");
        try {
            var config = ConfigLoader.loadConfig(path.toFile(), "Standalone").session();
            assertEquals("443", config.remotePort());
            assertEquals("localhost", config.remoteAddress());

            var session = YamlConfigurationLoader.builder().path(path).build().load().node("session");
            assertEquals(24444, session.node("remote-port").getInt());
            assertEquals("127.0.0.2", session.node("remote-address").getString());
            assertEquals("custom", session.node("session-info", "local-key").getString());
            assertFalse(session.hasChild("web-query-fallback"));
            assertFalse(session.node("session-info").hasChild("ip"));
            assertFalse(session.node("session-info").hasChild("port"));
            assertTrue(Files.readString(path).contains("Private signaling service"));

            System.setProperty(remotePort, "70000");
            var failure = assertThrows(IllegalArgumentException.class,
                () -> ConfigLoader.loadConfig(path.toFile(), "Standalone"));
            assertTrue(failure.getMessage().contains("-D" + remotePort));
            assertEquals(24444, YamlConfigurationLoader.builder().path(path).build().load()
                .node("session", "remote-port").getInt());
        } finally {
            restoreProperty(remotePort, originalPort);
            restoreProperty(remoteAddress, originalAddress);
        }
    }

    @Test
    void extensionMigratesOldPublicEndpointToAutoAndOmitsStandaloneDefaults(@TempDir Path directory) throws IOException {
        Path path = directory.resolve("config.yml");
        Files.writeString(path, """
            config-version: 2
            session:
              remote-address: old.example
              remote-port: 19999
              ice-port-range: old
            """);
        var config = ConfigLoader.loadConfig(path.toFile(), "Extension").session();
        assertEquals("auto", config.remoteAddress());
        assertEquals("auto", config.remotePort());
        var node = YamlConfigurationLoader.builder().path(path).build().load();
        assertFalse(node.node("session").hasChild("ice-port-range"));
        assertFalse(node.node("session").hasChild("query-server"));
        assertFalse(node.node("session").hasChild("session-info"));
        assertFalse(node.hasChild("debug-mode"));
    }

    @Test
    void autoAndExplicitPortsChooseTheCorrectSource() {
        assertEquals(19132, ConfigLoader.resolveRemotePort("auto", () -> 19132));
        assertEquals(24444, ConfigLoader.resolveRemotePort("auto", () -> 24444));
        assertEquals(65535, ConfigLoader.resolveRemotePort("65535", () -> {
            throw new AssertionError("An explicit port must take precedence");
        }));
        assertThrows(IllegalArgumentException.class, () -> ConfigLoader.resolveRemotePort("auto", () -> 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "65536", "999999999999999", "abc", "auto:19132", "1.0"})
    void rejectsInvalidExplicitPortBeforeSaving(String port, @TempDir Path directory) throws IOException {
        Path path = directory.resolve("config.yml");
        String invalid = "config-version: 8\nsession:\n  remote-port: " + port + "\n";
        Files.writeString(path, invalid);
        assertThrows(IllegalArgumentException.class, () -> ConfigLoader.loadConfig(path.toFile(), "Standalone"));
        assertEquals(invalid, Files.readString(path));
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
