package com.rtm516.mcxboxbroadcast.core.storage;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

public class FileStorageManager implements StorageManager {
    private static final String CACHE = "cache.json";
    private static final String SUB_SESSIONS = "sub_sessions.json";
    private static final String LAST_RESPONSE = "lastSessionResponse.json";
    private static final String CURRENT_RESPONSE = "currentSessionResponse.json";
    private static final String PLAYER_HISTORY = "player_history.db";
    private static final List<String> CACHE_FILES = List.of(CACHE, SUB_SESSIONS, LAST_RESPONSE, CURRENT_RESPONSE);
    private static final List<String> HISTORY_FILES = List.of(PLAYER_HISTORY, PLAYER_HISTORY + "-journal",
            PLAYER_HISTORY + "-wal", PLAYER_HISTORY + "-shm");

    private final Path cacheFolder;
    private final FileStorageManager root;
    private final String screenshotPath;
    private final PlayerHistoryStorage playerHistoryStorage;

    public FileStorageManager(String cacheFolder, String screenshotPath) {
        this(Paths.get(cacheFolder), screenshotPath, null);
    }

    FileStorageManager(Path cacheFolder, String screenshotPath, PlayerHistoryStorage history) {
        this.root = this;
        this.screenshotPath = screenshotPath;
        try {
            this.cacheFolder = Files.createDirectories(cacheFolder).toRealPath();
            if (!checkPath(this.cacheFolder, true)) {
                throw new NoSuchFileException(this.cacheFolder.toString());
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to create cache folder", e);
        }
        this.playerHistoryStorage = history != null ? history : new SqlitePlayerHistoryStorage(this.cacheFolder.resolve(PLAYER_HISTORY));
    }

    private FileStorageManager(FileStorageManager root, Path cacheFolder) {
        this.root = root;
        this.cacheFolder = cacheFolder;
        this.screenshotPath = root.screenshotPath;
        this.playerHistoryStorage = root.playerHistoryStorage;
    }

    private static boolean checkPath(Path path, boolean directory) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return false;
        }
        // Windows junctions can report both isDirectory() and isOther().
        if (attributes.isSymbolicLink() || attributes.isOther()
                || !(directory ? attributes.isDirectory() : attributes.isRegularFile())
                || !path.toString().equals(path.toRealPath().toString())) {
            throw new IOException("Unexpected cache path: " + path);
        }
        return true;
    }

    private boolean checkCacheFolder() throws IOException {
        if (!checkPath(root.cacheFolder, true)) {
            throw new NoSuchFileException(root.cacheFolder.toString());
        }
        return this == root || checkOwnedPath(cacheFolder, true);
    }

    private static boolean checkOwnedPath(Path path, boolean directory) throws IOException {
        if (!checkPath(path, directory)) {
            return false;
        }
        // Require the stored spelling even on file systems that resolve name aliases.
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(path.getParent(),
                entry -> entry.getFileName().toString().equals(path.getFileName().toString()))) {
            if (!entries.iterator().hasNext()) {
                throw new IOException("Cache path is an alias: " + path);
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return true;
    }

    private String read(String file, String missing) throws IOException {
        synchronized (root) {
            Path filePath = cacheFolder.resolve(file);
            if (!checkCacheFolder() || !checkOwnedPath(filePath, false)) {
                return missing;
            }
            try (var input = Files.newInputStream(filePath, LinkOption.NOFOLLOW_LINKS)) {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input.readAllBytes())).toString();
            }
        }
    }

    private void write(String file, String data) throws IOException {
        synchronized (root) {
            Path filePath = cacheFolder.resolve(file);
            boolean folderExists = checkCacheFolder();
            // Keep legacy clearing for caches and dumps, including invalid credentials.
            if (!SUB_SESSIONS.equals(file) && (data == null || data.isBlank())) {
                if (folderExists && checkOwnedPath(filePath, false)) {
                    Files.delete(filePath);
                }
                return;
            }
            if (data == null) {
                throw new IOException("Saved sub-session list requires JSON data");
            }
            if (!folderExists) {
                try {
                    Files.createDirectory(cacheFolder);
                } catch (FileAlreadyExistsException e) {
                    if (!checkCacheFolder()) {
                        throw e;
                    }
                }
                if (!checkCacheFolder()) {
                    throw new NoSuchFileException(cacheFolder.toString());
                }
            }
            checkOwnedPath(filePath, false);
            Path temporary = Files.createTempFile(cacheFolder, "." + file + "-", ".tmp");
            try {
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(data));
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(true);
                }
                if (!checkCacheFolder()) {
                    throw new NoSuchFileException(cacheFolder.toString());
                }
                checkOwnedPath(filePath, false);
                replace(temporary, filePath);
            } catch (IOException | RuntimeException failure) {
                try {
                    if (checkCacheFolder()) {
                        Files.deleteIfExists(temporary);
                    }
                } catch (IOException | RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }
    }

    void replace(Path temporary, Path file) throws IOException {
        // A non-atomic replacement can discard the previous file before failing.
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public String cache() throws IOException {
        return read(CACHE, "");
    }

    @Override
    public void cache(String data) throws IOException {
        write(CACHE, data);
    }

    @Override
    public String subSessions() throws IOException {
        return read(SUB_SESSIONS, null);
    }

    @Override
    public void subSessions(String data) throws IOException {
        write(SUB_SESSIONS, data);
    }

    @Override
    public String lastSessionResponse() throws IOException {
        return read(LAST_RESPONSE, "");
    }

    @Override
    public void lastSessionResponse(String data) throws IOException {
        write(LAST_RESPONSE, data);
    }

    @Override
    public String currentSessionResponse() throws IOException {
        return read(CURRENT_RESPONSE, "");
    }

    @Override
    public void currentSessionResponse(String data) throws IOException {
        write(CURRENT_RESPONSE, data);
    }

    @Override
    public StorageManager subSession(String id) throws IOException {
        if (this != root) {
            throw new IOException("Sub-session storage cannot contain another account");
        }
        StorageManager.validateSubSessionId(id);
        Path screenshot = screenshotPath == null ? null : Paths.get(screenshotPath).toAbsolutePath().normalize();
        boolean sharedScreenshot = screenshot != null && cacheFolder.equals(screenshot.getParent())
                && id.equalsIgnoreCase(screenshot.getFileName().toString());
        if (sharedScreenshot || CACHE_FILES.stream().anyMatch(id::equalsIgnoreCase)
                || HISTORY_FILES.stream().anyMatch(id::equalsIgnoreCase)) {
            throw new IOException("Sub-session ID is reserved by storage");
        }
        Path accountFolder;
        try {
            accountFolder = cacheFolder.resolve(id);
        } catch (InvalidPathException e) {
            throw new IOException("Invalid sub-session ID", e);
        }
        if (!cacheFolder.equals(accountFolder.getParent())) {
            throw new IOException("Sub-session folder must be a direct child of the cache folder");
        }
        FileStorageManager account = new FileStorageManager(root, accountFolder);
        synchronized (root) {
            account.checkCacheFolder();
        }
        return account;
    }

    @Override
    public File screenshot() {
        return new File(screenshotPath);
    }

    @Override
    public void cleanup() throws IOException {
        if (this == root) {
            throw new IOException("Cleanup requires sub-session storage");
        }
        synchronized (root) {
            if (!checkCacheFolder()) {
                return;
            }
            for (String file : CACHE_FILES) {
                Path filePath = cacheFolder.resolve(file);
                if (checkOwnedPath(filePath, false)) {
                    Files.delete(filePath);
                }
            }
            try {
                Files.delete(cacheFolder);
            } catch (DirectoryNotEmptyException ignored) {
                // Unrelated content keeps its directory.
            }
        }
    }

    @Override
    public PlayerHistoryStorage playerHistory() {
        return playerHistoryStorage;
    }

    public class SqlitePlayerHistoryStorage implements PlayerHistoryStorage {
        private Connection connection;

        public SqlitePlayerHistoryStorage(Path dbFile) {
            try {
                Class.forName("org.sqlite.JDBC");

                connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile);

                try (Statement createPlayersTable = connection.createStatement()) {
                    createPlayersTable.executeUpdate("CREATE TABLE IF NOT EXISTS players (xuid VARCHAR(32), lastSeen INTEGER, PRIMARY KEY(xuid));");
                }
            } catch (Exception e) {
                throw new RuntimeException("Failed to setup player history database", e);
            }
        }

        @Override
        public void lastSeen(String xuid, Instant lastSeen) throws IOException {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT OR REPLACE INTO players (xuid, lastSeen) VALUES ('" + xuid + "', " + lastSeen.getEpochSecond() + ");");
            } catch (Exception e) {
                throw new IOException("Failed to update player history for xuid: " + xuid, e);
            }
        }

        @Override
        public Instant lastSeen(String xuid) throws IOException {
            try (Statement statement = connection.createStatement()) {
                var resultSet = statement.executeQuery("SELECT lastSeen FROM players WHERE xuid = '" + xuid + "';");
                if (resultSet.next()) {
                    long lastSeenEpoch = resultSet.getLong("lastSeen");
                    return Instant.ofEpochSecond(lastSeenEpoch);
                } else {
                    return null;
                }
            } catch (Exception e) {
                throw new IOException("Failed to retrieve player history for xuid: " + xuid, e);
            }
        }

        @Override
        public void clear(String xuid) throws IOException {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM players WHERE xuid = '" + xuid + "';");
            } catch (Exception e) {
                throw new IOException("Failed to remove player history for xuid: " + xuid, e);
            }
        }
    }
}
