package com.rtm516.mcxboxbroadcast.core.storage;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

public interface StorageManager extends AutoCloseable {
    String cache() throws IOException;
    void cache(String data) throws IOException;

    /** Returns null only if the saved list is absent. */
    String subSessions() throws IOException;
    void subSessions(String data) throws IOException;

    String lastSessionResponse() throws IOException;
    void lastSessionResponse(String data) throws IOException;

    String currentSessionResponse() throws IOException;
    void currentSessionResponse(String data) throws IOException;

    /** Resolves an account without creating its directory. */
    StorageManager subSession(String id) throws IOException;

    /** Records cleanup intent before the parent removes this account from the saved list. */
    void markRemovalPending() throws IOException;

    /** The saved list is authoritative if the account is still listed. */
    boolean removalPending() throws IOException;

    File screenshot();

    /** Retires this sub-session handle and removes its owned files. Safe to retry. */
    void cleanup() throws IOException;

    PlayerHistoryStorage playerHistory();

    @Override
    default void close() throws IOException {
    }

    static void validateSubSessionId(String id) throws IOException {
        if (id == null || id.isBlank() || id.endsWith(".") || id.endsWith(" ")
                || InvalidId.CHARACTER.matcher(id).find() || InvalidId.DEVICE.matcher(id).matches()) {
            throw new IOException("Invalid sub-session ID");
        }
    }

    final class InvalidId {
        private static final Pattern CHARACTER = Pattern.compile("[/\\\\:<>\"|?*\\p{Cc}]");
        private static final Pattern DEVICE = Pattern.compile(
                "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[1-9¹²³])(?: *\\..*)?");

        private InvalidId() {
        }
    }

    interface PlayerHistoryStorage {
        Instant lastSeen(String xuid) throws IOException;
        void lastSeen(String xuid, Instant lastSeen) throws IOException;
        void clear(String xuid) throws IOException;

        /** Start tracking a friend on first observation without overwriting existing activity. */
        default Instant observe(String xuid, Instant now) throws IOException {
            synchronized (this) {
                Instant lastSeen = lastSeen(xuid);
                if (lastSeen == null) {
                    lastSeen(xuid, now);
                }
                return lastSeen;
            }
        }

        default void clearIfLastSeen(String xuid, Instant expected) throws IOException {
            synchronized (this) {
                if (expected != null && Objects.equals(lastSeen(xuid), expected)) {
                    clear(xuid);
                }
            }
        }
    }
}
