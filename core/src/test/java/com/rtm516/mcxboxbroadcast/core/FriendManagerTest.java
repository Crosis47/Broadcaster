package com.rtm516.mcxboxbroadcast.core;

import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.SentRequest;
import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.TestClock;
import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.TestLogger;
import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.XboxScript;
import com.rtm516.mcxboxbroadcast.core.configs.ConfigLoader;
import com.rtm516.mcxboxbroadcast.core.exceptions.XboxFriendsException;
import com.rtm516.mcxboxbroadcast.core.notifications.EmptyNotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.AuthCacheFixture;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class FriendManagerTest {
    private static final String EMPTY = "{\"people\":[]}";
    private static final String FRIENDS = """
        {"people":[{"xuid":"123","gamertag":"Player","isFriend":true,"preferredPlatforms":["PC"]}]}
        """;
    private static final String ADDED = "{\"xuid\":\"123\",\"isFriend\":true}";
    private static final String SENT = "{\"isFriend\":false,\"friendRequestSent\":true}";
    private static final Instant OLD_ACTIVITY = Instant.EPOCH;

    @TempDir Path directory;

    @Test
    void concurrentPollAndRtaSignalsShareOneDrainAndSkipGuestAccounts() throws Exception {
        try (var account = new Account(directory)) {
            var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone").friendSync();
            account.friends.init(config);
            var rta = new RtaWebsocketClient(account, "test-token");
            var field = SessionManagerCore.class.getDeclaredField("rtaWebsocket");
            field.setAccessible(true);
            field.set(account, rta);
            var retired = new RtaWebsocketClient(account, "retired-token");
            account.onRtaFriendChanged(retired);
            assertEquals(2, account.clock.tasks.size(), "Only the initial check and periodic poll");

            account.xbox.add(200, """
                {"people":[{"xuid":"4503599627370496","gamertag":"Guest"},{"xuid":"123","gamertag":"Player"}]}
                """);
            account.xbox.add(200, ADDED);
            account.xbox.add(201, "");
            account.xbox.add(200, EMPTY);
            account.xbox.onNextSend = () -> CompletableFuture.allOf(
                CompletableFuture.runAsync(account.clock.periodic),
                CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < 10; i++) {
                        account.onRtaFriendChanged(rta);
                    }
                })
            ).join();

            account.runReady();
            assertEquals(List.of("GET", "PUT", "POST", "GET"), account.methods());
            assertEquals(List.of(Constants.FRIEND_REQUESTS.getPath(), "/users/me/people/friends/v2/xuid(123)",
                Constants.CREATE_HANDLE.getPath(), Constants.FRIEND_REQUESTS.getPath()), account.paths());
            assertNotNull(account.history.lastSeen("123"));
            assertEquals(1, account.clock.tasks.size(), "Only the periodic poll remains");
        }
    }

    @Test
    void failedReadsPreserveAStableCacheAndUnavailableStatusNeverQueuesAnAdd() throws Exception {
        try (var account = new Account(directory)) {
            account.xbox.add(503, EMPTY);
            assertThrows(XboxFriendsException.class, account.friends::lastFriendCache);

            account.xbox.add(200, FRIENDS);
            var snapshot = account.friends.get();
            assertThrows(UnsupportedOperationException.class, snapshot::clear);
            snapshot.get(0).xuid = "999";
            snapshot.get(0).preferredPlatforms.clear();

            account.xbox.add(200, "");
            account.xbox.add(200, "{\"people\":[null]}");
            account.xbox.add(403, EMPTY);
            for (int i = 0; i < 3; i++) {
                assertThrows(XboxFriendsException.class, account.friends::get);
            }
            var cached = account.friends.lastFriendCache().get(0);
            assertEquals("123", cached.xuid);
            assertEquals(List.of("PC"), cached.preferredPlatforms);

            account.xbox.add(429, "{\"isFriend\":false}");
            assertThrows(XboxFriendsException.class, () -> account.friends.addIfRequired("124", "Unavailable"));
            account.xbox.add(200, "{}");
            assertThrows(XboxFriendsException.class, () -> account.friends.addIfRequired("124", "Malformed"));
            account.xbox.add(200, ADDED);
            assertFalse(account.friends.addIfRequired("123", "Already a friend"));
            account.runReady();
            assertTrue(account.methods().stream().allMatch("GET"::equals));
        }
    }

    @Test
    void lateListReadCannotOverwriteAMutationSnapshot() throws Exception {
        try (var account = new Account(directory)) {
            account.xbox.add(200, FRIENDS);
            var original = account.friends.get();
            account.xbox.add(204, "");
            account.xbox.add(200, FRIENDS);
            account.xbox.onNextSend = () -> {
                account.friends.remove("123", null);
                account.runReady();
            };
            assertThrows(XboxFriendsException.class, account.friends::get);
            assertEquals(1, original.size());
            assertTrue(account.friends.lastFriendCache().isEmpty());
        }
    }

    @Test
    void lateAddCannotConsumeAnExplicitRemove() throws Exception {
        try (var account = new Account(directory)) {
            account.xbox.add(200, EMPTY);
            account.friends.get();
            account.xbox.add(200, ADDED);
            account.xbox.add(204, "");
            account.xbox.onNextSend = () -> account.friends.remove("123", "Player");
            account.friends.add("123", "Player");
            account.runReady();
            assertEquals(List.of("GET", "PUT", "DELETE"), account.methods());
            assertTrue(account.friends.lastFriendCache().isEmpty());
            assertEquals(List.of("clear 123"), account.history.changes);
        }
    }

    @Test
    void lateRemoveCannotConsumeANewerAddOrClearItsHistory() throws Exception {
        try (var account = new Account(directory)) {
            account.xbox.add(200, FRIENDS);
            account.friends.get();
            account.xbox.add(204, "");
            account.xbox.add(200, ADDED);
            account.xbox.onNextSend = () -> account.friends.add("123", "Player");
            account.friends.remove("123", "Player");
            account.runReady();
            assertEquals(List.of("GET", "DELETE", "PUT"), account.methods());
            assertEquals("123", account.friends.lastFriendCache().get(0).xuid);
            assertEquals(List.of("seen 123"), account.history.changes);
        }
    }

    @Test
    void pendingPollAndLateRelationshipReadCannotOverrideExplicitRemoval() throws Exception {
        try (var account = new Account(directory)) {
            account.xbox.add(200, FRIENDS);
            account.xbox.add(204, "");
            account.xbox.onNextSend = () -> account.friends.remove("123", "Player");
            account.friends.acceptPendingFriendRequests();
            account.runReady();

            account.xbox.add(200, "{\"isFriend\":false}");
            account.xbox.add(204, "");
            account.xbox.onNextSend = () -> account.friends.remove("124", "Other player");
            assertFalse(account.friends.addIfRequired("124", "Other player"));
            account.runReady();

            account.xbox.add(200, "{\"isFriend\":false}");
            account.xbox.add(200, SENT);
            assertTrue(account.friends.addIfRequired("125", "New player"));
            account.runReady();
            assertEquals(List.of("GET", "DELETE", "GET", "DELETE", "GET", "PUT"), account.methods());
            assertEquals(List.of("clear 123", "clear 124"), account.history.changes);
        }
    }

    @Test
    void permanentErrorsAndInvalidSuccessRepliesDoNotCommit() throws Exception {
        try (var account = new Account(directory)) {
            assertThrows(IllegalArgumentException.class, () -> account.friends.add("bad ID", "Invalid"));
            account.xbox.add(200, EMPTY);
            account.friends.get();
            account.xbox.add(403, ADDED);
            account.xbox.add(400, "{\"code\":1015}");
            account.xbox.add(200, "{\"isFriend\":false}");
            account.xbox.add(200, "{\"xuid\":\"999\",\"isFriend\":true}");
            account.xbox.add(200, "{}");
            account.xbox.add(200, "null");
            account.friends.add("120", "Forbidden");
            account.friends.remove("121", "Invalid");
            account.friends.add("123", "Player");
            account.runReady();
            assertEquals(List.of("GET", "PUT", "DELETE", "PUT"), account.methods());
            assertEquals(Duration.ofSeconds(1), account.clock.nextDelay());
            account.clock.advance(Duration.ofSeconds(60));
            assertEquals(7, account.methods().size());
            assertTrue(account.clock.tasks.isEmpty());
            assertTrue(account.friends.lastFriendCache().isEmpty());
            assertTrue(account.history.changes.isEmpty());
        }
    }

    @Test
    void repeatedRateLimitsAreBoundedAndAddAndRemoveKeepIndependentDeadlines() {
        try (var account = new Account(directory)) {
            account.xbox.add(429, "", "Retry-After", "5");
            account.friends.add("123", "Player");
            account.runReady();
            assertEquals(Duration.ofSeconds(5), account.clock.nextDelay());
            var replacedWakeup = account.clock.tasks.element();

            account.xbox.add(429, "", "Retry-After", "2");
            account.friends.remove("124", "Other player");
            account.runReady();
            assertTrue(replacedWakeup.isCancelled());
            replacedWakeup.command.run();
            assertEquals(List.of("PUT", "DELETE"), account.methods());
            assertEquals(Duration.ofSeconds(2), account.clock.nextDelay());

            account.xbox.add(204, "");
            account.clock.advance(Duration.ofSeconds(2));
            assertEquals(Duration.ofSeconds(3), account.clock.nextDelay());

            account.xbox.add(429, "");
            account.xbox.add(429, "", "Retry-After", "unparseable");
            account.xbox.add(429, "", "Retry-After", "0");
            account.clock.advance(Duration.ofSeconds(3));
            assertEquals(Duration.ofSeconds(2), account.clock.nextDelay());
            account.clock.advance(Duration.ofSeconds(2));
            assertEquals(Duration.ofSeconds(4), account.clock.nextDelay());
            account.clock.advance(Duration.ofSeconds(60));
            assertEquals(List.of("PUT", "DELETE", "DELETE", "PUT", "PUT", "PUT"), account.methods());
            assertEquals(List.of("clear 124"), account.history.changes);
            assertTrue(account.clock.tasks.isEmpty());
        }
    }

    @Test
    void httpDateDefersRetryAndACompetingRequestCodeCanRecover() {
        try (var account = new Account(directory)) {
            account.xbox.add(429, "", "Retry-After", "Fri, 1 Jan 2100 00:00:00 GMT");
            account.friends.add("123", "Delayed");
            account.runReady();
            assertTrue(account.clock.nextDelay().compareTo(Duration.ofDays(1)) > 0);

            // A conflict from People can be retried on an independently ready operation.
            account.xbox.add(409, "{\"code\":1039}");
            account.xbox.add(204, "");
            account.friends.remove("124", "Conflict");
            account.runReady();
            assertEquals(Duration.ofSeconds(1), account.clock.nextDelay());
            account.clock.advance(Duration.ofSeconds(1));
            assertEquals(List.of("PUT", "DELETE", "DELETE"), account.methods());
        }
    }

    @Test
    void pendingPollRejectsErrorBodiesAndCoalescesSignalsDuringBackoff() {
        try (var account = new Account(directory)) {
            account.xbox.add(503, FRIENDS);
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(List.of("GET"), account.methods());
            assertEquals(Duration.ofSeconds(1), account.clock.nextDelay());

            account.xbox.add(200, EMPTY);
            account.friends.acceptPendingFriendRequests();
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(List.of("GET"), account.methods());
            account.clock.advance(Duration.ofSeconds(1));
            assertEquals(List.of("GET", "GET"), account.methods());
            assertTrue(account.clock.tasks.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1011, 1049})
    void restrictionDeclinesAndNotifiesOnce(int code) {
        try (var account = new Account(directory)) {
            account.xbox.add(403, "{\"code\":" + code + "}");
            account.xbox.add(204, "");
            account.xbox.add(200, FRIENDS);
            account.friends.add("123", "Player");
            account.runReady();
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(List.of("PUT", "DELETE", "GET"), account.methods());
            assertEquals(List.of("Player 123"), account.notifications.restrictions);
            assertTrue(account.history.changes.isEmpty());
        }
    }

    @Test
    void fullListEndsTheExistingAddBatchAndKeepsNewerIntents() {
        try (var account = new Account(directory)) {
            account.xbox.add(400, "{\"code\":1028}");
            account.xbox.add(204, "");
            account.xbox.add(200, SENT);
            account.xbox.onNextSend = () -> {
                account.friends.remove("123", "Player");
                account.friends.add("125", "New");
            };
            account.friends.add("122", "First");
            account.friends.add("123", "Player");
            account.friends.add("124", "Old add");
            account.runReady();
            assertEquals(List.of("/users/me/people/friends/v2/xuid(122)",
                "/users/me/people/friends/v2/xuid(123)", "/users/me/people/friends/v2/xuid(125)"), account.paths());
            assertEquals(List.of("PUT", "DELETE", "PUT"), account.methods());
        }
    }

    @Test
    void expiryAbortsOnFailedReadAndThenQueuesRemovalFromFreshData() throws Exception {
        try (var account = new Account(directory)) {
            var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone").friendSync();
            account.loadSubSessions(config);
            account.history.players.put("123", OLD_ACTIVITY);
            account.xbox.add(503, FRIENDS);
            account.expireFriends();
            account.runReady();
            assertEquals(List.of("GET"), account.methods());

            account.xbox.add(200, FRIENDS);
            account.xbox.add(204, "");
            account.expireFriends();
            assertEquals(List.of("GET", "GET"), account.methods());
            account.runReady();
            assertEquals(List.of("GET", "GET", "DELETE"), account.methods());
            assertTrue(account.friends.lastFriendCache().isEmpty());
        }
    }

    @Test
    void stoppedChildCannotCommitLateFriendResultOrRescheduleIt() throws Exception {
        try (var account = new Account(directory)) {
            var child = new SubSessionManager("child", account, account.storageManager(), null, account.logger()) {
                @Override public String getTokenHeader() { return "test-token"; }
                @Override long nanoTime() { return account.clock.now; }
            };
            FriendManager friends = new FriendManager(null, account.logger(), child) {
                @Override HttpResponse<String> sendRequest(HttpRequest request) { return account.xbox.send(request); }
            };
            account.xbox.add(200, EMPTY);
            friends.get();
            account.xbox.add(200, ADDED);
            account.xbox.onNextSend = child::cancelAccountWork;
            friends.add("123", "Late");
            account.runReady();
            friends.acceptPendingFriendRequests();
            account.clock.advance(Duration.ofMinutes(1));
            assertEquals(List.of("GET", "PUT"), account.methods());
            assertTrue(friends.lastFriendCache().isEmpty());
            assertTrue(account.history.changes.isEmpty());
            assertFalse(account.clock.isShutdown());
        }
    }

    @Test
    void stoppedRequesterCannotRunItsQueuedParentSideAdd() throws Exception {
        try (var account = new Account(directory)) {
            var child = new SubSessionManager("child", account, account.storageManager(), null, account.logger());
            account.xbox.add(200, "{\"isFriend\":false}");
            assertTrue(account.friends.addIfRequired("123", "Child", child));
            child.cancelAccountWork();

            account.xbox.add(204, "");
            account.friends.remove("124", "Other player");
            account.runReady();
            assertEquals(List.of("GET", "DELETE"), account.methods());
            assertEquals(List.of("clear 124"), account.history.changes);
        }
    }

    private static final class History implements StorageManager.PlayerHistoryStorage {
        final Map<String, Instant> players = new HashMap<>();
        final List<String> changes = new ArrayList<>();

        @Override public Instant lastSeen(String xuid) { return players.get(xuid); }

        @Override public void lastSeen(String xuid, Instant time) {
            players.put(xuid, time);
            changes.add("seen " + xuid);
        }

        @Override public void clear(String xuid) {
            players.remove(xuid);
            changes.add("clear " + xuid);
        }
    }

    private static final class Notifications extends EmptyNotificationManager {
        final List<String> restrictions = new ArrayList<>();

        Notifications() { super(new TestLogger()); }

        @Override public void sendFriendRestrictionNotification(String gamertag, String xuid) {
            restrictions.add(gamertag + " " + xuid);
        }
    }

    private static final class Account extends SessionManager implements AutoCloseable {
        final History history;
        final Notifications notifications;
        final TestClock clock;
        final XboxScript xbox = new XboxScript();
        final FriendManager friends = new FriendManager(null, logger, this) {
            @Override HttpResponse<String> sendRequest(HttpRequest request) { return xbox.send(request); }
        };

        Account(Path directory) {
            this(directory, new History(), new TestClock(), new Notifications());
        }

        private Account(Path directory, History history, TestClock clock, Notifications notifications) {
            super(new AuthCacheFixture(directory.resolve("cache"), history), notifications, new TestLogger(), clock, new TestClock());
            this.history = history;
            this.clock = clock;
            this.notifications = notifications;
        }

        void runReady() { clock.advance(Duration.ZERO); }
        List<String> methods() { return xbox.requests.stream().map(SentRequest::method).toList(); }
        List<String> paths() { return xbox.requests.stream().map(SentRequest::path).toList(); }

        @Override public FriendManager friendManager() { return friends; }
        @Override public String getTokenHeader() { return "test-token"; }
        @Override public String getXuid() { return "100"; }
        @Override public String getSessionId() { return "test-session"; }
        @Override long nanoTime() { return clock.now; }
        @Override public void close() { shutdown(); }
    }
}
