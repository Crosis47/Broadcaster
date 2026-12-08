package com.rtm516.mcxboxbroadcast.core.storage;

import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.SessionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SubSessionStorageTest {
    private static final String LEGACY_ID = ".Legacy-Account_2.7";
    private static final String SAVED = "[\"" + LEGACY_ID + "\"]";

    @TempDir
    Path temporary;
    private Path root;
    private Path savedList;
    private TestFileStorage storage;

    @BeforeEach
    void openStorage() throws IOException {
        root = Files.createDirectory(temporary.resolve("cache")).toRealPath();
        savedList = root.resolve("sub_sessions.json");
        storage = new TestFileStorage(root);
    }

    @Test
    void removesLegacyAccountArtifactsOnlyAfterSavingTheList() throws Exception {
        Path account = createLegacyAccount();
        Path rootCache = Files.writeString(root.resolve("cache.json"), "primary");
        Path sibling = Files.createDirectory(root.resolve("Sibling"));
        Path siblingCache = Files.writeString(sibling.resolve("cache.json"), "sibling");
        Path unrelated = Files.createDirectory(account.resolve("unrelated"));
        Path sentinel = Files.writeString(unrelated.resolve("cache.json"), "sentinel");
        StorageManager legacy = storage.subSession(LEGACY_ID);
        assertEquals("legacy auth", legacy.cache());
        legacy.currentSessionResponse("{}");
        legacy.lastSessionResponse("{}");

        assertEquals("Removed sub-session with ID " + LEGACY_ID, remove(LEGACY_ID));

        assertEquals("[]", Files.readString(savedList));
        assertFalse(Files.exists(account.resolve("cache.json")));
        assertFalse(Files.exists(account.resolve("currentSessionResponse.json")));
        assertFalse(Files.exists(account.resolve("lastSessionResponse.json")));
        assertEquals("sentinel", Files.readString(sentinel));
        assertEquals("primary", Files.readString(rootCache));
        assertEquals("sibling", Files.readString(siblingCache));
    }

    @Test
    void preservesAuthClearingAndRemovesAnEmptyAccountDirectory() throws Exception {
        Path account = createLegacyAccount();
        StorageManager legacy = storage.subSession(LEGACY_ID);
        legacy.cache(" ");
        assertEquals("", legacy.cache());
        assertFalse(Files.exists(account.resolve("cache.json")));
        assertEquals("Removed sub-session with ID " + LEGACY_ID, remove(LEGACY_ID));
        assertFalse(Files.exists(account));
        assertThrows(IOException.class, storage::cleanup);
        assertThrows(IOException.class, () -> legacy.subSession("another"));
        assertEquals("[]", Files.readString(savedList));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", ".", "..", "../unrelated", "a/b", "a\\b", "C:drive-relative", "C:\\absolute",
            "a:stream", "legacy.", "legacy ", "CON", "nul.json", "LPT².log", "COM1 .txt", "CONOUT$",
            "cache.json", "PLAYER_HISTORY.DB", "sub_sessions.json", "screenshot.jpg"})
    void rejectsInvalidIdsForBothAdminOperationsAndStorage(String id) throws Exception {
        Path sentinel = Files.writeString(temporary.resolve("unrelated"), "preserve");
        assertThrows(IOException.class, () -> storage.subSession(id));
        RecordingLogger logger = new RecordingLogger();
        SessionManager manager = new SessionManager(storage, null, logger);
        try {
            manager.addSubSession(id);
            assertEquals("Failed to open sub-session storage", logger.next());
            manager.removeSubSession(id);
            assertEquals("Failed to open sub-session storage", logger.next());
        } finally {
            manager.shutdown();
        }
        assertEquals("preserve", Files.readString(sentinel));
        assertNull(storage.subSessions());
    }

    @Test
    void rejectsExistingCaseAliasesOnCaseInsensitiveStorage() throws Exception {
        createLegacyAccount();
        String wrongCase = ".legacy-account_2.7";
        if (Files.exists(root.resolve(wrongCase))) {
            assertThrows(IOException.class, () -> storage.subSession(wrongCase));
        } else {
            assertEquals("", storage.subSession(wrongCase).cache());
        }
    }

    @Test
    void rejectsRedirectedAccountEvenWithAnExistingStorageHandle() throws Exception {
        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Path sentinel = Files.writeString(outside.resolve("cache.json"), "outside");
        Path account = root.resolve(LEGACY_ID);
        StorageManager handle = storage.subSession(LEGACY_ID);
        assertFalse(Files.exists(account));

        redirectDirectory(account, outside);
        try {
            assertThrows(IOException.class, () -> storage.subSession(LEGACY_ID));
            assertThrows(IOException.class, handle::cache);
            assertThrows(IOException.class, () -> handle.cache("new value"));
            assertThrows(IOException.class, handle::cleanup);
            assertEquals("outside", Files.readString(sentinel));
            Files.writeString(savedList, SAVED);
            assertEquals("Failed to remove sub-session Other", remove("Other"));
            assertEquals(SAVED, Files.readString(savedList));
        } finally {
            Files.delete(account);
        }

        Files.createDirectory(account);
        Path artifact = account.resolve("cache.json");
        redirectDirectory(artifact, outside);
        try {
            assertThrows(IOException.class, handle::cache);
            assertThrows(IOException.class, () -> handle.cache("new value"));
            assertThrows(IOException.class, () -> handle.cache(""));
            assertThrows(IOException.class, handle::cleanup);
            assertEquals("outside", Files.readString(sentinel));
        } finally {
            Files.delete(artifact);
        }

        Path marker = account.resolve(".removal-pending");
        redirectDirectory(marker, outside);
        try {
            assertThrows(IOException.class, handle::removalPending);
            assertThrows(IOException.class, handle::markRemovalPending);
            assertThrows(IOException.class, handle::cleanup);
            assertEquals("outside", Files.readString(sentinel));
        } finally {
            Files.delete(marker);
        }
    }

    @Test
    void failedReplacementPreservesBytesAndPreventsSuccessfulRemoval() throws Exception {
        Path account = createLegacyAccount();
        byte[] previous = Files.readAllBytes(savedList);
        storage.failReplacement = true;

        assertEquals("Failed to remove sub-session " + LEGACY_ID, remove(LEGACY_ID));
        assertEquals(savedList, storage.replacementTarget);
        assertArrayEquals(previous, Files.readAllBytes(savedList));
        assertEquals("legacy auth", Files.readString(account.resolve("cache.json")));
        try (var entries = Files.list(root)) {
            assertEquals(2, entries.count());
        }

        storage = new TestFileStorage(root);
        assertEquals("Removed sub-session with ID " + LEGACY_ID, remove(LEGACY_ID));
        assertEquals("[]", Files.readString(savedList));
        assertFalse(Files.exists(account));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "null", "{}", "[", "[null]", "[42]", "[true]",
            "['legacy']", "[\"../outside\"]", "[\"NUL.json\"]", "[\".Legacy-Account_2.7\", \"../outside\"]"})
    void invalidSavedListCannotAuthorizeRemovalOrBeOverwritten(String json) throws Exception {
        Path account = createLegacyAccount();
        Files.writeString(savedList, json);
        byte[] previous = Files.readAllBytes(savedList);

        assertEquals("Failed to remove sub-session " + LEGACY_ID, remove(LEGACY_ID));
        assertArrayEquals(previous, Files.readAllBytes(savedList));
        assertEquals("legacy auth", Files.readString(account.resolve("cache.json")));
        assertNull(storage.replacementTarget);
    }

    @Test
    void absentAndFailedReadsHaveDifferentOutcomes() throws Exception {
        assertNull(storage.subSessions());
        assertEquals("Sub-session does not exist with that ID", remove(LEGACY_ID));
        Path account = createLegacyAccount();
        Files.delete(savedList);
        Files.createDirectory(savedList);

        assertThrows(IOException.class, storage::subSessions);
        assertEquals("Failed to remove sub-session " + LEGACY_ID, remove(LEGACY_ID));
        assertEquals("legacy auth", Files.readString(account.resolve("cache.json")));
    }

    @Test
    void cleanupFailureCanBeRetriedAfterRestartWithoutTouchingUnrelatedFiles() throws Exception {
        Path account = createLegacyAccount();
        Path authCache = account.resolve("cache.json");
        Path sentinel = Files.writeString(account.resolve("sentinel"), "preserve");
        storage.deniedDeletion = authCache;

        assertEquals("Failed to remove sub-session " + LEGACY_ID, remove(LEGACY_ID));
        assertEquals("[]", Files.readString(savedList));
        assertEquals("legacy auth", Files.readString(authCache));
        assertEquals("preserve", Files.readString(sentinel));

        storage = new TestFileStorage(root);
        storage.deniedDeletion = authCache;
        assertEquals("Failed to remove sub-session " + LEGACY_ID, remove(LEGACY_ID));
        assertEquals("legacy auth", Files.readString(authCache));

        storage.deniedDeletion = null;
        assertEquals("Removed sub-session with ID " + LEGACY_ID, remove(LEGACY_ID));
        assertFalse(Files.exists(authCache));
        assertEquals("preserve", Files.readString(sentinel));
        assertEquals("[]", Files.readString(savedList));
        assertEquals("Sub-session does not exist with that ID", remove(LEGACY_ID));
    }

    private void redirectDirectory(Path link, Path target) throws IOException, InterruptedException {
        if (!OS.WINDOWS.isCurrentOs()) {
            Files.createSymbolicLink(link, target);
            return;
        }
        Process junction = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
                link.toString(), target.toString()).redirectErrorStream(true).start();
        if (!junction.waitFor(10, TimeUnit.SECONDS)) {
            junction.destroyForcibly();
            fail("Timed out creating junction fixture");
        }
        String output = new String(junction.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assumeTrue(junction.exitValue() == 0, "Junction creation unavailable: " + output.strip());
    }

    private Path createLegacyAccount() throws IOException {
        Path account = Files.createDirectory(root.resolve(LEGACY_ID));
        Files.writeString(account.resolve("cache.json"), "legacy auth");
        Files.writeString(savedList, SAVED);
        return account;
    }

    private String remove(String id) throws InterruptedException {
        RecordingLogger logger = new RecordingLogger();
        SessionManager manager = new SessionManager(storage, null, logger);
        try {
            manager.removeSubSession(id);
            return logger.next();
        } finally {
            manager.shutdown();
            assertTrue(manager.scheduledThread().awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(logger.messages.isEmpty(), "Expected a single removal outcome");
        }
    }

    private static final class TestFileStorage extends FileStorageManager {
        private final Path savedListPath;
        private boolean failReplacement;
        private Path replacementTarget;
        private Path deniedDeletion;

        private TestFileStorage(Path root) {
            super(root, root.resolve("screenshot.jpg").toString(), new StorageManager.PlayerHistoryStorage() {
                @Override public Instant lastSeen(String xuid) { throw new AssertionError("Unexpected player history read"); }
                @Override public void lastSeen(String xuid, Instant time) { throw new AssertionError("Unexpected player history write"); }
                @Override public void clear(String xuid) { throw new AssertionError("Unexpected player history delete"); }
            });
            savedListPath = root.resolve("sub_sessions.json");
        }

        @Override
        void replace(Path staged, Path target) throws IOException {
            if (target.equals(savedListPath)) {
                replacementTarget = target;
                if (failReplacement) {
                    assertEquals(target.getParent(), staged.getParent());
                    assertEquals("[]", Files.readString(staged));
                    throw new AtomicMoveNotSupportedException(staged.toString(), target.toString(), "simulated");
                }
            }
            super.replace(staged, target);
        }

        @Override
        void deleteOwnedFile(Path path) throws IOException {
            if (path.equals(deniedDeletion)) {
                throw new AccessDeniedException(path.toString());
            }
            super.deleteOwnedFile(path);
        }
    }

    private static final class RecordingLogger implements Logger {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

        private String next() throws InterruptedException {
            String message = messages.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "Expected a command outcome");
            return message;
        }

        @Override public void info(String message) { messages.add(message); }
        @Override public void warn(String message) { messages.add(message); }
        @Override public void error(String message) { messages.add(message); }
        @Override public void error(String message, Throwable error) { messages.add(message); }
        @Override public void debug(String message) { }
        @Override public Logger prefixed(String prefix) { return this; }
    }
}
