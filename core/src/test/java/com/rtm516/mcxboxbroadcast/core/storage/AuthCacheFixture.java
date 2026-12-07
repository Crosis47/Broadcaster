package com.rtm516.mcxboxbroadcast.core.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;

public final class AuthCacheFixture extends FileStorageManager {
    private int writes;
    private boolean failCommit;

    public AuthCacheFixture(Path directory) {
        this(directory, new PlayerHistoryStorage() {
            @Override public Instant lastSeen(String xuid) { throw new AssertionError("Unexpected player history read"); }
            @Override public void lastSeen(String xuid, Instant time) { throw new AssertionError("Unexpected player history write"); }
            @Override public void clear(String xuid) { throw new AssertionError("Unexpected player history delete"); }
        });
    }

    public AuthCacheFixture(Path directory, PlayerHistoryStorage history) {
        super(directory, directory.resolve("screenshot.jpg").toString(), history);
    }

    public int writes() {
        return writes;
    }

    public void failCommit() {
        failCommit = true;
    }

    @Override
    void replace(Path staged, Path target) throws IOException {
        if (failCommit) {
            throw new IOException("Simulated cache commit failure");
        }
        super.replace(staged, target);
        writes++;
    }
}
