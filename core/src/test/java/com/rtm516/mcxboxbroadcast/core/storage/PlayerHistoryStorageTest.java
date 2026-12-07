package com.rtm516.mcxboxbroadcast.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class PlayerHistoryStorageTest {
    @TempDir Path directory;

    @Test
    void readsTheExistingDatabaseAndUpdatesOnlyTheBoundXuid() throws Exception {
        Path database = directory.resolve("player_history.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE players (xuid VARCHAR(32), lastSeen INTEGER, PRIMARY KEY(xuid));");
            statement.executeUpdate("INSERT INTO players VALUES ('123', 100), ('456', 200);");
        }

        try (var root = new FileStorageManager(directory.toString(), null)) {
            var history = root.playerHistory();
            String literalXuid = "7' OR 1=1 --";
            assertNull(history.lastSeen(literalXuid));
            history.lastSeen(literalXuid, Instant.ofEpochSecond(10));
            assertEquals(Instant.ofEpochSecond(10), history.lastSeen(literalXuid));
            history.clear(literalXuid);
            assertNull(history.lastSeen(literalXuid));

            try (var child = root.subSession("child")) {
                assertSame(history, child.playerHistory());
                assertEquals(Instant.ofEpochSecond(100), child.playerHistory().lastSeen("123"));
            }
            assertEquals(Instant.ofEpochSecond(100), history.observe("123", Instant.ofEpochSecond(300)));
            history.lastSeen("123", Instant.ofEpochSecond(300));
            history.lastSeen("123", Instant.ofEpochSecond(250));
            history.clearIfLastSeen("123", Instant.ofEpochSecond(100));
            assertEquals(Instant.ofEpochSecond(300), history.lastSeen("123"));
            assertEquals(Instant.ofEpochSecond(200), history.lastSeen("456"));
            root.close();
            root.close();
            assertThrows(IOException.class, () -> history.lastSeen("123"));
        }

        try (var reopened = new FileStorageManager(directory.toString(), null)) {
            var history = reopened.playerHistory();
            assertEquals(Instant.ofEpochSecond(300), history.lastSeen("123"));
            assertEquals(Instant.ofEpochSecond(200), history.lastSeen("456"));
            history.clearIfLastSeen("123", Instant.ofEpochSecond(300));
            assertNull(history.lastSeen("123"));
            assertEquals(Instant.ofEpochSecond(200), history.lastSeen("456"));
        }
    }
}
