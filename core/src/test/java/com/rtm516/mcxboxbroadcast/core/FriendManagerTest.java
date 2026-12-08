package com.rtm516.mcxboxbroadcast.core;

import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.SentRequest;
import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.TestClock;
import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.TestLogger;
import com.rtm516.mcxboxbroadcast.core.SessionLifecycleTest.XboxScript;
import com.rtm516.mcxboxbroadcast.core.configs.ConfigLoader;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.XboxFriendsException;
import com.rtm516.mcxboxbroadcast.core.notifications.EmptyNotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.AuthCacheFixture;
import com.rtm516.mcxboxbroadcast.core.storage.FileStorageManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
            account.history.players.put("123", OLD_ACTIVITY);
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
            account.history.players.put("123", OLD_ACTIVITY);
            account.history.players.put("124", OLD_ACTIVITY);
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
            account.history.players.put("124", OLD_ACTIVITY);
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
    @ValueSource(ints = {429, 503})
    void persistentPendingRequestRecoversAfterTransientExhaustion(int status) {
        try (var account = new Account(directory)) {
            account.xbox.add(200, FRIENDS);
            for (int attempt = 0; attempt < 3; attempt++) {
                account.xbox.add(503, "");
            }
            account.xbox.add(status, "", "Retry-After", "20");
            account.friends.acceptPendingFriendRequests();
            account.clock.advance(Duration.ofSeconds(7));
            assertEquals(List.of("GET", "PUT", "PUT", "PUT", "PUT"), account.methods());
            assertTrue(account.clock.tasks.isEmpty());

            for (int signal = 0; signal < 3; signal++) {
                account.xbox.add(200, FRIENDS);
                account.friends.acceptPendingFriendRequests();
                account.friends.acceptPendingFriendRequests();
                account.runReady();
                assertTrue(account.clock.tasks.isEmpty());
                account.clock.advance(Duration.ofSeconds(6));
            }
            assertEquals(List.of("GET", "PUT", "PUT", "PUT", "PUT", "GET", "GET", "GET"), account.methods());

            account.clock.advance(Duration.ofSeconds(2));
            assertEquals(8, account.methods().size());
            account.xbox.add(200, FRIENDS);
            account.xbox.add(200, ADDED);
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(List.of("GET", "PUT", "PUT", "PUT", "PUT", "GET", "GET", "GET", "GET", "PUT"), account.methods());
            assertEquals(List.of("seen 123"), account.history.changes);
            assertTrue(account.clock.tasks.isEmpty());
        }
    }

    @Test
    void terminalFailureStaysSuppressedWhileTheSameRequestIsPending() {
        try (var account = new Account(directory)) {
            account.xbox.add(200, FRIENDS);
            account.xbox.add(403, "");
            account.friends.acceptPendingFriendRequests();
            account.runReady();

            for (int poll = 0; poll < 3; poll++) {
                account.clock.advance(Duration.ofMinutes(1));
                account.xbox.add(200, FRIENDS);
                account.friends.acceptPendingFriendRequests();
                account.runReady();
            }
            assertEquals(List.of("GET", "PUT", "GET", "GET", "GET"), account.methods());
            assertTrue(account.clock.tasks.isEmpty());

            account.xbox.add(200, EMPTY);
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            account.xbox.add(200, FRIENDS);
            account.xbox.add(200, ADDED);
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(List.of("GET", "PUT", "GET", "GET", "GET", "GET", "GET", "PUT"), account.methods());
        }
    }

    @Test
    void explicitRemovalSupersedesAutomaticAddDuringBackoff() {
        try (var account = new Account(directory)) {
            account.xbox.add(200, FRIENDS);
            account.xbox.add(429, "", "Retry-After", "20");
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(Duration.ofSeconds(20), account.clock.nextDelay());

            account.xbox.add(204, "");
            account.xbox.add(200, EMPTY);
            account.friends.remove("123", "Player");
            account.friends.acceptPendingFriendRequests();
            account.runReady();
            assertEquals(List.of("GET", "PUT", "DELETE", "GET"), account.methods());
            account.clock.advance(Duration.ofSeconds(20));
            assertEquals(4, account.methods().size());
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
            account.history.players.put("124", OLD_ACTIVITY);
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

    @Test
    void partialExpirySurvivesRestartAndClearsOnlyAfterTheRemainingRemoval() throws Exception {
        try (var account = realAccount()) {
            account.storageManager().subSessions("[\"child\"]");
            account.loadAccounts(friendConfig());
            var history = account.storageManager().playerHistory();
            history.lastSeen("123", OLD_ACTIVITY);
            account.xbox.add(200, FRIENDS);
            account.child.xbox.add(200, FRIENDS);
            account.xbox.add(204, "");
            account.child.xbox.add(403, "");
            account.expireFriends();
            account.runReady();
            assertEquals(List.of("GET", "DELETE"), account.methods());
            assertEquals(List.of("GET", "DELETE"), account.child.methods());
            assertEquals(OLD_ACTIVITY, history.lastSeen("123"));
        }

        try (var account = realAccount()) {
            account.loadAccounts(friendConfig());
            var history = account.storageManager().playerHistory();
            assertEquals(OLD_ACTIVITY, history.lastSeen("123"));
            account.xbox.add(200, EMPTY);
            account.child.xbox.add(200, FRIENDS);
            account.child.xbox.add(204, "");
            account.expireFriends();
            account.runReady();
            assertEquals(List.of("GET"), account.methods());
            assertEquals(List.of("GET", "DELETE"), account.child.methods());
            assertNull(history.lastSeen("123"));
        }
    }

    @Test
    void inactiveSavedChildBlocksExpiryAndIsProtectedAfterRetry() throws Exception {
        try (var account = realAccount()) {
            account.storageManager().subSessions("[\"child\"]");
            account.failChildLogin = true;
            account.loadAccounts(friendConfig());
            var history = account.storageManager().playerHistory();
            history.lastSeen("101", OLD_ACTIVITY);
            history.lastSeen("123", OLD_ACTIVITY);
            account.expireFriends();
            assertTrue(account.methods().isEmpty());
            assertEquals("[\"child\"]", account.storageManager().subSessions());
            assertEquals(OLD_ACTIVITY, history.lastSeen("101"));

            account.failChildLogin = false;
            account.clock.advance(Duration.ofSeconds(30));
            account.logins.advance(Duration.ZERO);
            account.xbox.add(200, """
                {"people":[{"xuid":"101","gamertag":"Managed"},{"xuid":"123","gamertag":"Other"}]}
                """);
            account.child.xbox.add(200, EMPTY);
            account.xbox.add(204, "");
            account.expireFriends();
            account.runReady();
            assertEquals(List.of(Constants.FRIENDS.getPath(), "/users/me/people/friends/v2/xuid(123)"), account.paths());
            assertEquals(OLD_ACTIVITY, history.lastSeen("101"));
            assertNull(history.lastSeen("123"));
        }
    }

    @Test
    void savedAccountWithoutARegistryEntryAlsoBlocksExpiry() throws Exception {
        try (var account = realAccount()) {
            account.loadAccounts(friendConfig());
            account.storageManager().subSessions("[\"not-started\"]");
            account.expireFriends();
            assertTrue(account.methods().isEmpty());
        }
    }

    @Test
    void activityWhilePreparingARetriedDeleteSupersedesExpiry() throws Exception {
        try (var account = realAccount()) {
            account.loadAccounts(friendConfig());
            var history = account.storageManager().playerHistory();
            history.lastSeen("123", OLD_ACTIVITY);
            account.xbox.add(200, FRIENDS);
            account.xbox.add(429, "", "Retry-After", "5");
            account.expireFriends();
            account.runReady();
            assertEquals(List.of("GET", "DELETE"), account.methods());

            Instant fresh = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            account.onTokenRequest = () -> assertDoesNotThrow(() -> history.lastSeen("123", fresh));
            account.clock.advance(Duration.ofSeconds(5));
            assertEquals(List.of("GET", "DELETE"), account.methods(), "No destructive retry after activity");
            assertEquals(fresh, history.lastSeen("123"));
        }
    }

    @Test
    void activityAfterTheFirstAccountDispatchStopsTheRestAndSurvivesItsSuccess() throws Exception {
        try (var account = realAccount()) {
            account.storageManager().subSessions("[\"child\"]");
            account.loadAccounts(friendConfig());
            var history = account.storageManager().playerHistory();
            history.lastSeen("123", OLD_ACTIVITY);
            account.xbox.add(200, FRIENDS);
            account.child.xbox.add(200, FRIENDS);
            account.expireFriends();

            Instant fresh = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            account.xbox.onNextSend = () -> assertDoesNotThrow(() -> history.lastSeen("123", fresh));
            account.xbox.add(204, "");
            account.runReady();
            assertEquals(List.of("GET", "DELETE"), account.methods());
            assertEquals(List.of("GET"), account.child.methods());
            assertEquals(fresh, history.lastSeen("123"));
        }
    }

    @Test
    void explicitReaddSupersedesExpiryAndManualRemovalClearsOnlyTheLastRelationship() throws Exception {
        try (var account = realAccount()) {
            account.storageManager().subSessions("[\"child\"]");
            account.loadAccounts(friendConfig());
            var history = account.storageManager().playerHistory();
            history.lastSeen("123", OLD_ACTIVITY);
            account.xbox.add(200, FRIENDS);
            account.child.xbox.add(200, FRIENDS);
            account.expireFriends();
            account.friends.add("123", "Player");
            account.xbox.add(200, ADDED);
            account.runReady();
            Instant refreshed = history.lastSeen("123");
            assertTrue(refreshed.isAfter(OLD_ACTIVITY));
            assertEquals(List.of("GET", "PUT"), account.methods());
            assertEquals(List.of("GET"), account.child.methods());

            account.friends.remove("123", "Player");
            account.xbox.add(204, "");
            account.child.xbox.add(200, FRIENDS);
            account.runReady();
            assertEquals(refreshed, history.lastSeen("123"));

            account.child.friends.remove("123", "Player");
            account.child.xbox.add(204, "");
            account.xbox.add(200, EMPTY);
            account.runReady();
            assertNull(history.lastSeen("123"));
        }
    }

    @Test
    void expiryReportsTerminalOutcomesAndCancellation() {
        try (var account = new Account(directory)) {
            var applied = account.friends.expire("123", "Player", () -> true);
            var failure = account.friends.expire("124", "Failure", () -> true);
            var superseded = account.friends.expire("125", "New activity", () -> false);
            account.xbox.add(204, "");
            account.xbox.add(403, "");
            account.runReady();
            assertEquals(FriendManager.MutationOutcome.APPLIED, applied.join());
            assertEquals(FriendManager.MutationOutcome.FAILED, failure.join());
            assertEquals(FriendManager.MutationOutcome.SUPERSEDED, superseded.join());

            var cancelled = account.friends.expire("126", "Cancelled", () -> true);
            account.shutdown();
            assertEquals(FriendManager.MutationOutcome.CANCELLED, cancelled.join());
            assertEquals(List.of("DELETE", "DELETE"), account.methods());
        }
    }

    @Test
    void realRootStorageClosesOnceAfterOwnedWorkDrains() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        var storage = new FileStorageManager(directory.resolve("cache").toString(), null) {
            @Override public void close() throws IOException {
                closes.incrementAndGet();
                super.close();
            }
        };
        var manager = new SessionManager(storage, null, new TestLogger());
        var running = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var finishWork = new CountDownLatch(1);
        var history = storage.playerHistory();
        history.lastSeen("123", OLD_ACTIVITY);
        var child = new SubSessionManager("child", manager, storage.subSession("child"), null, manager.logger());
        child.shutdown();
        assertEquals(OLD_ACTIVITY, history.lastSeen("123"));

        manager.scheduleAccountJob(() -> {
            running.countDown();
            try {
                finishWork.await();
            } catch (InterruptedException e) {
                cancelled.countDown();
                while (finishWork.getCount() > 0) {
                    try {
                        finishWork.await();
                    } catch (InterruptedException ignored) {
                        // Wait for the controlled job to finish despite cancellation.
                    }
                }
            }
        }, Duration.ZERO);
        try {
            assertTrue(running.await(5, TimeUnit.SECONDS));
            var closing = CompletableFuture.runAsync(manager::shutdown);
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            assertFalse(closing.isDone());
            assertEquals(0, closes.get());
            assertEquals(OLD_ACTIVITY, history.lastSeen("123"));
            finishWork.countDown();
            closing.get(5, TimeUnit.SECONDS);
            manager.shutdown();
            assertEquals(1, closes.get());
            assertThrows(IOException.class, () -> history.lastSeen("123"));
        } finally {
            finishWork.countDown();
            manager.shutdown();
        }
    }

    private CoreConfig.FriendSyncConfig friendConfig() throws IOException {
        var config = directory.resolve("expiry.yml");
        Files.writeString(config, """
            friend-sync:
              auto-friend: false
            """);
        return ConfigLoader.loadConfig(config.toFile(), "Standalone").friendSync();
    }

    private Account realAccount() {
        return new Account(new FileStorageManager(directory.resolve("real-cache").toString(), null), new History(),
            new TestClock(), new TestClock(), new Notifications());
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
        final TestClock logins;
        AccountChild child;
        boolean failChildLogin;
        Runnable onTokenRequest = () -> {};
        final XboxScript xbox = new XboxScript();
        final FriendManager friends = new FriendManager(null, logger, this) {
            @Override HttpResponse<String> sendRequest(HttpRequest request) { return xbox.send(request); }
            @Override CompletableFuture<HttpResponse<String>> sendRequestAsync(HttpRequest request) {
                return CompletableFuture.completedFuture(xbox.send(request));
            }
        };

        Account(Path directory) {
            this(directory, new History(), new TestClock(), new Notifications());
        }

        private Account(Path directory, History history, TestClock clock, Notifications notifications) {
            this(new AuthCacheFixture(directory.resolve("cache"), history), history, clock, new TestClock(), notifications);
        }

        private Account(StorageManager storage, History history, TestClock clock, TestClock logins, Notifications notifications) {
            super(storage, notifications, new TestLogger(), clock, logins);
            this.history = history;
            this.clock = clock;
            this.logins = logins;
            this.notifications = notifications;
        }

        void loadAccounts(CoreConfig.FriendSyncConfig config) {
            loadSubSessions(config);
            logins.advance(Duration.ZERO);
        }

        @Override SubSessionManager createSubSession(String id, StorageManager storage) {
            child = new AccountChild(id, this, storage);
            return child;
        }

        void runReady() { clock.advance(Duration.ZERO); }
        List<String> methods() { return xbox.requests.stream().map(SentRequest::method).toList(); }
        List<String> paths() { return xbox.requests.stream().map(SentRequest::path).toList(); }

        @Override public FriendManager friendManager() { return friends; }
        @Override public String getTokenHeader() {
            onTokenRequest.run();
            return "test-token";
        }
        @Override public String getXuid() { return "100"; }
        @Override public String getSessionId() { return "test-session"; }
        @Override long nanoTime() { return clock.now; }
        @Override public void close() { shutdown(); }
    }

    private static final class AccountChild extends SubSessionManager {
        final Account parent;
        final XboxScript xbox = new XboxScript();
        final FriendManager friends = new FriendManager(null, logger, this) {
            @Override HttpResponse<String> sendRequest(HttpRequest request) { return xbox.send(request); }
            @Override CompletableFuture<HttpResponse<String>> sendRequestAsync(HttpRequest request) {
                return CompletableFuture.completedFuture(xbox.send(request));
            }
        };

        AccountChild(String id, Account parent, StorageManager storage) {
            super(id, parent, storage, null, parent.logger());
            this.parent = parent;
        }

        @Override public void init() throws SessionCreationException {
            if (parent.failChildLogin) {
                throw new SessionCreationException("Controlled login failure");
            }
            initialized = true;
        }

        List<String> methods() { return xbox.requests.stream().map(SentRequest::method).toList(); }
        @Override public FriendManager friendManager() { return friends; }
        @Override public String getTokenHeader() { return "test-token"; }
        @Override public String getXuid() { return "101"; }
        @Override long nanoTime() { return parent.clock.now; }
    }
}
