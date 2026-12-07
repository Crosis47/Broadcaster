package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonParser;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationCancelledException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationException;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.AuthCacheFixture;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.HttpResponse;
import net.lenni0451.commons.httpclient.handler.HttpResponseHandler;
import net.lenni0451.commons.httpclient.requests.HttpRequest;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.msa.exception.MsaRequestException;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import net.raphimc.minecraftauth.msa.model.MsaToken;
import net.raphimc.minecraftauth.msa.request.MsaDeviceCodeRequest;
import net.raphimc.minecraftauth.msa.request.MsaDeviceCodeTokenRequest;
import net.raphimc.minecraftauth.msa.request.MsaRefreshTokenRequest;
import net.raphimc.minecraftauth.playfab.model.PlayFabEntityToken;
import net.raphimc.minecraftauth.playfab.model.PlayFabToken;
import net.raphimc.minecraftauth.playfab.request.PlayFabLoginWithXboxRequest;
import net.raphimc.minecraftauth.util.TimeUtil;
import net.raphimc.minecraftauth.xbl.exception.XblRequestException;
import net.raphimc.minecraftauth.xbl.model.XblDeviceToken;
import net.raphimc.minecraftauth.xbl.model.XblSisuTokens;
import net.raphimc.minecraftauth.xbl.model.XblTitleToken;
import net.raphimc.minecraftauth.xbl.model.XblUserProfile;
import net.raphimc.minecraftauth.xbl.model.XblUserToken;
import net.raphimc.minecraftauth.xbl.model.XblXstsToken;
import net.raphimc.minecraftauth.xbl.request.XblDeviceAuthenticateRequest;
import net.raphimc.minecraftauth.xbl.request.XblSisuAuthorizeRequest;
import net.raphimc.minecraftauth.xbl.request.XblUserProfileSettingsRequest;
import net.raphimc.minecraftauth.xbl.request.XblXstsAuthorizeRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class AuthManagerTest {
    private static final long FUTURE = Long.MAX_VALUE;
    private static final String V4_SAVE = "{\"nested\":{\"refreshToken\":\"fixture-v4\"}}";
    private static final XblXstsToken XSTS = new XblXstsToken(FUTURE, "xsts", "hash");
    private static final XblUserProfile PROFILE = new XblUserProfile("123", Map.of("Gamertag", "Test Player"));
    private static final PlayFabToken PLAY_FAB = new PlayFabToken(
            new PlayFabEntityToken(FUTURE, "entity-token", "id", "type"), "playfab-id", "ticket");

    @TempDir
    Path temporary;
    private AuthCacheFixture storage;
    private final RecordingLogger logger = new RecordingLogger();
    private final FixtureClient client = new FixtureClient();
    private Field clockOffset;
    private Object previousClockOffset;

    @BeforeEach
    void prepare() throws Exception {
        storage = new AuthCacheFixture(temporary);
        // Signed requests normally perform an out-of-band clock check with a separate client.
        clockOffset = TimeUtil.class.getDeclaredField("CLIENT_TIME_OFFSET");
        clockOffset.setAccessible(true);
        previousClockOffset = clockOffset.get(null);
        clockOffset.set(null, Duration.ZERO);
    }

    @AfterEach
    void restoreClock() throws IllegalAccessException {
        if (clockOffset != null) {
            clockOffset.set(null, previousClockOffset);
        }
    }

    @Test
    void cachedAuthUsesOnlyTheRequestedCredentialAndOneListenerOfEachKind() throws Exception {
        storage.cache(cachedSave());
        AuthManager auth = auth(null);
        AtomicInteger calls = new AtomicInteger();
        auth.setOnDeviceTokenRefreshCallback(() -> fail("Replaced callback ran"));

        var ready = auth.getManager();
        assertSame(ready, auth.getCachedManager());
        assertEquals("Test Player", auth.getGamertag());
        assertEquals("123", auth.getXuid());
        assertEquals("ticket", auth.getPlayfabSessionTicket());
        assertEquals(2, storage.writes());

        auth.setOnDeviceTokenRefreshCallback(calls::incrementAndGet);
        auth.setOnDeviceTokenRefreshCallback(calls::incrementAndGet);
        ready.getPlayFabToken().set(null);
        assertSame(ready, auth.getManager());
        assertEquals(XSTS, auth.credential(ready, manager -> manager.getXboxLiveXstsToken().getUpToDate()));
        assertTrue(client.requests.isEmpty());

        ready.getXblDeviceToken().set(new XblDeviceToken(FUTURE, "updated", "device-id"));
        assertEquals(1, calls.get());
        assertEquals(4, storage.writes());
        auth.setOnDeviceTokenRefreshCallback(null);
        ready.getXblDeviceToken().set(new XblDeviceToken(FUTURE, "updated again", "device-id"));
        assertEquals(1, calls.get());
        assertEquals(5, storage.writes());

        auth.close();
        ready.getXblDeviceToken().set(new XblDeviceToken(FUTURE, "after close", "device-id"));
        assertEquals(1, calls.get());
        assertEquals(5, storage.writes());
    }

    @Test
    void migratesV4AndValidatesTokensOnceBeforeSavingV5() throws Exception {
        storage.cache(V4_SAVE);
        AuthManager auth = auth(null);

        var ready = auth.getManager();

        assertSame(ready, auth.getManager());
        assertEquals("123", auth.getXuid());
        assertEquals(List.of(MsaRefreshTokenRequest.class, XblDeviceAuthenticateRequest.class, XblSisuAuthorizeRequest.class,
                XblXstsAuthorizeRequest.class, XblXstsAuthorizeRequest.class, PlayFabLoginWithXboxRequest.class,
                XblUserProfileSettingsRequest.class), client.requests);
        assertTrue(JsonParser.parseString(storage.cache()).getAsJsonObject().has("_saveVersion"));
        assertEquals(2, storage.writes());
    }

    @Test
    void freshLoginRemainsPrivateAndHasOneOwnerUntilAllTokensAreReady() throws Exception {
        CountDownLatch fetchingProfile = new CountDownLatch(1);
        CountDownLatch releaseProfile = new CountDownLatch(1);
        client.profileRequest = () -> {
            fetchingProfile.countDown();
            await(releaseProfile);
            return PROFILE;
        };
        AuthManager auth = auth(new NotificationManager() {
            @Override
            public void sendSessionExpiredNotification(String verificationUri, String userCode) {
                throw new IllegalArgumentException("Webhook secret " + userCode);
            }

            @Override
            public void sendFriendRestrictionNotification(String username, String xuid) {
                fail("Unexpected friend notification");
            }
        });

        FutureTask<BedrockAuthManager> owner = new FutureTask<>(auth::getManager);
        FutureTask<BedrockAuthManager> duplicate = new FutureTask<>(auth::getManager);
        Thread ownerThread = start(owner);
        Thread duplicateThread = null;
        try {
            assertTrue(fetchingProfile.await(3, TimeUnit.SECONDS));
            duplicateThread = start(duplicate);
            waitUntilWaiting(duplicateThread);
            assertNull(auth.getCachedManager());
            assertEquals("", storage.cache());
            assertFalse(duplicate.isDone());
            releaseProfile.countDown();

            assertSame(owner.get(3, TimeUnit.SECONDS), duplicate.get(3, TimeUnit.SECONDS));
            assertEquals(1, client.count(MsaDeviceCodeRequest.class));
            assertEquals(1, client.count(PlayFabLoginWithXboxRequest.class));
            assertEquals(1, storage.writes());
            assertTrue(logger.infos.stream().anyMatch(message -> message.contains("fixture-user-code")));
            assertTrue(logger.warnings.stream().noneMatch(message -> message.contains("fixture-user-code")));
        } finally {
            releaseProfile.countDown();
            ownerThread.interrupt();
            if (duplicateThread != null) {
                duplicateThread.interrupt();
            }
        }
    }

    @Test
    void closingDuringAuthenticationFencesLateCacheWrites() throws Exception {
        CountDownLatch fetchingProfile = new CountDownLatch(1);
        CountDownLatch releaseProfile = new CountDownLatch(1);
        client.profileRequest = () -> {
            fetchingProfile.countDown();
            await(releaseProfile);
            return PROFILE;
        };
        AuthManager auth = auth(null);
        var login = new FutureTask<>(() -> assertThrows(AuthenticationCancelledException.class, auth::getManager));
        Thread owner = start(login);
        try {
            assertTrue(fetchingProfile.await(3, TimeUnit.SECONDS));
            auth.close();
            storage.cache("replacement credential");
            releaseProfile.countDown();

            assertNotNull(login.get(3, TimeUnit.SECONDS));
            assertNull(auth.getCachedManager());
            assertThrows(AuthenticationCancelledException.class, auth::getManager);
            assertEquals("replacement credential", storage.cache());
            assertEquals(1, storage.writes());
        } finally {
            releaseProfile.countDown();
            owner.interrupt();
        }
    }

    @Test
    void ownerCancellationIsTypedAndSharedWithoutInterruptingWaiters() throws Exception {
        CountDownLatch polling = new CountDownLatch(1);
        client.deviceTokenRequest = () -> {
            polling.countDown();
            throw msaError("authorization_pending");
        };
        AuthManager auth = auth(null);
        FutureTask<AuthenticationCancelledException> owner = new FutureTask<>(() -> {
            var failure = assertThrows(AuthenticationCancelledException.class, auth::getManager);
            assertTrue(Thread.currentThread().isInterrupted());
            return failure;
        });
        FutureTask<AuthenticationCancelledException> duplicate = new FutureTask<>(() -> {
            var failure = assertThrows(AuthenticationCancelledException.class, auth::getManager);
            assertFalse(Thread.currentThread().isInterrupted());
            return failure;
        });

        Thread ownerThread = start(owner);
        Thread duplicateThread = null;
        try {
            assertTrue(polling.await(3, TimeUnit.SECONDS));
            duplicateThread = start(duplicate);
            waitUntilWaiting(duplicateThread);
            ownerThread.interrupt();

            var cancellation = owner.get(3, TimeUnit.SECONDS);
            assertInstanceOf(InterruptedException.class, cancellation.getCause());
            assertSame(cancellation, duplicate.get(3, TimeUnit.SECONDS));
            assertNull(auth.getCachedManager());
            assertEquals("", storage.cache());
            assertEquals(1, client.count(MsaDeviceCodeRequest.class));
        } finally {
            ownerThread.interrupt();
            if (duplicateThread != null) {
                duplicateThread.interrupt();
            }
        }
    }

    @Test
    void failedRefreshAndFailedReloginPreserveThePreviousCache() throws Exception {
        storage.cache(V4_SAVE);
        AuthManager auth = auth(null);
        IOException transientFailure = new IOException("Temporary transport failure");
        client.refreshRequest = () -> { throw transientFailure; };

        assertSame(transientFailure, assertThrows(AuthenticationException.class, auth::getManager).getCause());
        assertNull(auth.getCachedManager());
        assertEquals(0, client.count(MsaDeviceCodeRequest.class));
        assertEquals(V4_SAVE, storage.cache());
        assertEquals(1, storage.writes());

        MsaRequestException expired = msaError("invalid_grant");
        client.refreshRequest = () -> { throw expired; };
        client.deviceTokenRequest = () -> { throw expired; };
        assertSame(expired, assertThrows(AuthenticationException.class, auth::getManager).getCause());
        assertNull(auth.getCachedManager());
        assertEquals(1, client.count(MsaDeviceCodeRequest.class));
        assertEquals(V4_SAVE, storage.cache());
        assertEquals(1, storage.writes());

        client.deviceTokenRequest = AuthManagerTest::msaToken;
        assertSame(auth.getManager(), auth.getCachedManager());
        assertEquals(2, client.count(MsaDeviceCodeRequest.class));
        assertTrue(JsonParser.parseString(storage.cache()).getAsJsonObject().has("_saveVersion"));
    }

    @Test
    void failedAuthCacheCommitKeepsThePriorJsonAndCleansTheStagingFile() throws Exception {
        storage.cache(V4_SAVE);
        storage.failCommit();

        AuthManager auth = auth(null);
        assertSame(auth.getManager(), auth.getCachedManager());

        assertEquals(V4_SAVE, storage.cache());
        assertEquals(1, storage.writes());
        try (var paths = Files.list(temporary)) {
            assertEquals(List.of("cache.json"), paths.map(path -> path.getFileName().toString()).toList());
        }
        assertTrue(logger.warnings.contains("Could not save the authentication cache."));
    }

    @Test
    void runtimeInvalidGrantReplacesTheGenerationAndRetiresItsListeners() throws Exception {
        storage.cache(cachedSave());
        AuthManager auth = auth(null);
        AtomicInteger callbacks = new AtomicInteger();
        auth.setOnDeviceTokenRefreshCallback(callbacks::incrementAndGet);
        BedrockAuthManager previous = auth.getManager();
        MsaRequestException expired = msaError("invalid_grant");

        String ticket = auth.credential(previous, manager -> {
            if (manager == previous) {
                throw expired;
            }
            return manager.getPlayFabToken().getUpToDate().getSessionTicket();
        });

        assertEquals("ticket", ticket);
        var replacement = auth.getCachedManager();
        assertNotSame(previous, replacement);
        assertEquals(1, client.count(MsaDeviceCodeRequest.class));
        assertEquals(0, callbacks.get());
        int writes = storage.writes();
        previous.getXblDeviceToken().set(new XblDeviceToken(FUTURE, "retired", "device-id"));
        assertEquals(writes, storage.writes());
        replacement.getXblDeviceToken().set(new XblDeviceToken(FUTURE, "active", "device-id"));
        assertEquals(writes + 1, storage.writes());
        assertEquals(1, callbacks.get());
    }

    @Test
    void xboxAgeVerificationRemainsTypedWithItsCause() throws Exception {
        storage.cache(V4_SAVE);
        XblRequestException age = new XblRequestException(response(401),
                XblRequestException.XO_E_ACCOUNT_AGE_VERIFICATION_REQUIRED);
        client.profileRequest = () -> { throw age; };
        AuthManager auth = auth(null);

        var failure = assertThrows(AgeVerificationException.class, auth::getManager);

        assertSame(age, failure.getCause());
        assertTrue(failure.getMessage().contains("xbox.com"));
        assertNull(auth.getCachedManager());
        assertEquals(V4_SAVE, storage.cache());
        assertEquals(1, storage.writes());
    }

    @Test
    void unreadableCacheFailsSessionInitializationBeforeAnySignInOrSessionWork() throws Exception {
        Files.createDirectory(temporary.resolve("cache.json"));
        AuthManager auth = auth(null);
        assertInstanceOf(IOException.class, assertThrows(AuthenticationException.class, auth::getManager).getCause());
        assertTrue(client.requests.isEmpty());

        SessionManager session = new SessionManager(storage, null, logger);
        try {
            assertInstanceOf(IOException.class, assertThrows(AuthenticationException.class, session::init).getCause());
            assertFalse(session.initialized);
        } finally {
            session.shutdown();
        }
    }

    private AuthManager auth(NotificationManager notifications) {
        return new AuthManager(notifications, storage, logger, () -> client);
    }

    private String cachedSave() {
        var cached = BedrockAuthManager.create(client, Constants.BEDROCK_CODEC.getMinecraftVersion()).login(msaToken());
        cached.getXboxLiveXstsToken().set(XSTS);
        cached.getPlayFabToken().set(PLAY_FAB);
        cached.getXboxUserProfile().set(PROFILE);
        return BedrockAuthManager.toJson(cached).toString();
    }

    private static MsaToken msaToken() {
        return new MsaToken(FUTURE, "access-token", "refresh-token");
    }

    private static HttpResponse response(int status) throws IOException {
        return new HttpResponse(URI.create("https://example.invalid").toURL(), status, new byte[0], Map.of());
    }

    private static MsaRequestException msaError(String error) throws IOException {
        return new MsaRequestException(response(400), error, error);
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private static Thread start(FutureTask<?> task) {
        Thread thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void waitUntilWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(Thread.State.WAITING, thread.getState());
    }

    @FunctionalInterface
    private interface Reply<T> {
        T get() throws IOException;
    }

    private static final class FixtureClient extends HttpClient {
        private final List<Class<?>> requests = new CopyOnWriteArrayList<>();
        private Reply<MsaToken> refreshRequest = AuthManagerTest::msaToken;
        private Reply<MsaToken> deviceTokenRequest = AuthManagerTest::msaToken;
        private Reply<XblUserProfile> profileRequest = () -> PROFILE;

        @Override
        @SuppressWarnings("unchecked")
        public <T extends HttpRequest & HttpResponseHandler<R>, R> R executeAndHandle(T request) throws IOException {
            requests.add(request.getClass());
            if (request instanceof MsaDeviceCodeRequest) {
                return (R) new MsaDeviceCode(FUTURE, 60000, "fixture-device-code", "fixture-user-code", "https://example.invalid/sign-in");
            }
            if (request instanceof MsaDeviceCodeTokenRequest) {
                return (R) deviceTokenRequest.get();
            }
            if (request instanceof MsaRefreshTokenRequest) {
                return (R) refreshRequest.get();
            }
            if (request instanceof XblDeviceAuthenticateRequest) {
                return (R) new XblDeviceToken(FUTURE, "device-token", "device-id");
            }
            if (request instanceof XblSisuAuthorizeRequest) {
                return (R) new XblSisuTokens(new XblUserToken(FUTURE, "user-token", "hash"),
                        new XblTitleToken(FUTURE, "title-token", "title-id"), XSTS);
            }
            if (request instanceof XblXstsAuthorizeRequest) {
                return (R) XSTS;
            }
            if (request instanceof XblUserProfileSettingsRequest) {
                return (R) profileRequest.get();
            }
            if (request instanceof PlayFabLoginWithXboxRequest) {
                return (R) PLAY_FAB;
            }
            throw new AssertionError("Unexpected auth request " + request.getClass());
        }

        private long count(Class<?> type) {
            return requests.stream().filter(type::equals).count();
        }
    }

    private static final class RecordingLogger implements Logger {
        private final List<String> infos = new CopyOnWriteArrayList<>();
        private final List<String> warnings = new CopyOnWriteArrayList<>();

        @Override public void info(String message) { infos.add(message); }
        @Override public void warn(String message) { warnings.add(message); }
        @Override public void error(String message) { fail(message); }
        @Override public void error(String message, Throwable error) { fail(message, error); }
        @Override public void debug(String message) { }
        @Override public Logger prefixed(String prefix) { return this; }
    }
}
