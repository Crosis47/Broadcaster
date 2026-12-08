package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonParser;
import com.rtm516.mcxboxbroadcast.core.configs.ConfigLoader;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationCancelledException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.models.session.JoinSessionRequest;
import com.rtm516.mcxboxbroadcast.core.nethernet.HttpRelaySignaling;
import com.rtm516.mcxboxbroadcast.core.storage.FileStorageManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import com.rtm516.mcxboxbroadcast.core.storage.AuthCacheFixture;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import io.netty.handler.timeout.IdleStateEvent;
import net.raphimc.minecraftauth.bedrock.model.MinecraftSession;
import org.java_websocket.enums.HandshakeState;
import org.java_websocket.handshake.HandshakeImpl1Client;
import org.java_websocket.handshake.HandshakeImpl1Server;
import org.cloudburstmc.netty.channel.nethernet.signaling.IceServerInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLSession;
import java.lang.reflect.Proxy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Delayed;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class SessionLifecycleTest {
    private TestSession session;
    private TestClock clock;

    @BeforeEach
    void start() throws Exception {
        clock = new TestClock();
        session = new TestSession(clock);
        session.createSession(false);
        session.startLifecycle();
    }

    @AfterEach
    void stop() {
        session.shutdown();
        session.relays.forEach(relay -> relay.socket.finishAndReleaseAll());
        clock.shutdownNow();
    }

    @Test
    void failedOptionalShowcaseRunsAfterPublicationAndTransportRecreationSkipsIt(@TempDir Path directory) throws Exception {
        var screenshot = Files.writeString(directory.resolve("screenshot.jpg"), "invalid image").toFile();
        StorageManager storage = (StorageManager) Proxy.newProxyInstance(StorageManager.class.getClassLoader(),
                new Class<?>[]{StorageManager.class}, (proxy, method, arguments) -> {
                    assertEquals("screenshot", method.getName());
                    return screenshot;
                });
        var worker = new TestClock();
        var broadcast = new TestSession(worker, storage);
        List<String> requests = new ArrayList<>();
        broadcast.gallery = new GalleryManager(broadcast.log, () -> "123", () -> "test-token",
                (request, limit, deadline) -> {
                    assertEquals(1, broadcast.publications);
                    requests.add(request.method());
                    return new GalleryManager.Response(200,
                            "{\"result\":{\"showcasedImages\":[]}}".getBytes(StandardCharsets.UTF_8));
                });
        try {
            broadcast.createSession(true);
            assertEquals("handle-1", broadcast.sessionInfo.getHandleId());
            assertTrue(requests.isEmpty());
            worker.advance(Duration.ZERO);
            assertEquals(List.of("GET"), requests);
            assertEquals("handle-1", broadcast.sessionInfo.getHandleId());
            assertTrue(broadcast.currentRelay().isActive());
            broadcast.createSession(false);
            worker.advance(Duration.ZERO);
            assertEquals("handle-2", broadcast.sessionInfo.getHandleId());
            assertEquals(List.of("GET"), requests);
        } finally {
            broadcast.shutdown();
            broadcast.relays.forEach(relay -> relay.socket.finishAndReleaseAll());
            worker.shutdownNow();
        }
    }

    @Test
    void initialTransportAndPublicationRetryOnOneManagerAndSkippedTicksStayQuiet(@TempDir Path directory) throws Exception {
        var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone");
        var manager = new TestBootstrapManager();
        manager.failures.add(new SessionCreationException("Relay unavailable", new ClosedChannelException()));
        manager.failures.add(new SessionRateLimitException("Xbox activity handle creation", "25"));
        manager.failures.add(new SessionCreationException("Xbox activity handle unavailable", new XboxResponse.StatusException(503)));
        var lifecycle = new BroadcastLifecycle(config, manager.log, () -> manager,
            new SessionInfo("Host", "World", 1, 10, "localhost", 19132), generation -> {}, generation -> {}, true);
        try {
            lifecycle.restart();
            assertNull(lifecycle.current().readyManager());
            manager.clock.advance(Duration.ZERO);
            assertEquals(1, manager.attempts);
            manager.clock.advance(manager.clock.nextDelay());
            assertEquals(2, manager.attempts);
            assertEquals(Duration.ofSeconds(25), manager.clock.nextDelay());
            manager.clock.advance(Duration.ofSeconds(24));
            assertNull(lifecycle.current().readyManager());
            manager.clock.advance(Duration.ofSeconds(1));
            assertEquals(3, manager.attempts);
            assertNull(lifecycle.current().readyManager());
            manager.clock.advance(manager.clock.nextDelay());
            assertEquals(4, manager.attempts);
            assertSame(manager, lifecycle.current().readyManager());

            manager.clock.periodic.run();
            assertEquals(0, manager.writes);
            assertFalse(manager.log.messages.contains("Updated session!"));
            manager.writable = true;
            manager.clock.periodic.run();
            assertEquals(1, manager.writes);
            assertTrue(manager.log.messages.contains("Updated session!"));
        } finally {
            lifecycle.stop();
        }
    }

    @Test
    void restartCancelsOwnedProbesAndOldCallbacksCannotTouchTheReplacement(@TempDir Path directory) throws Exception {
        var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone");
        var old = new TestBootstrapManager();
        var next = new TestBootstrapManager();
        var managers = new ArrayDeque<>(List.of(old, next));
        var lateProbe = new CompletableFuture<String>();
        var lifecycle = new BroadcastLifecycle(config, old.log, managers::removeFirst,
            new SessionInfo("Initial host", "Initial world", 1, 10, "localhost", 19132), generation -> {
                if (!lateProbe.isDone()) {
                    generation.probe(() -> lateProbe).thenAccept(host -> generation.updateDetails(details -> details.setHostName(host)));
                }
            }, generation -> {}, false);
        try {
            lifecycle.restart();
            var retired = lifecycle.current();
            old.clock.advance(Duration.ZERO);
            retired.updateDetails(details -> {
                details.setHostName("Last known host");
                details.setWorldName("Last known world");
                details.setPlayers(5);
            });
            lifecycle.restart();
            assertTrue(old.isStopped());
            assertTrue(lateProbe.isCancelled());
            old.restart();
            old.clock.periodic.run();
            assertEquals(0, old.writes);
            retired.updateDetails(details -> details.setHostName("Stale ping"));
            retired.ifActive(() -> fail("Retired diagnostics ran"));

            next.clock.advance(Duration.ZERO);
            assertSame(next, lifecycle.current().readyManager());
            assertEquals("Last known host", next.sessionInfo().getHostName());
            assertEquals("Last known world", next.sessionInfo().getWorldName());
            assertEquals(5, next.sessionInfo().getPlayers());
            assertEquals(1, next.attempts);
        } finally {
            lifecycle.stop();
        }
        assertTrue(next.isStopped());
        assertNull(lifecycle.current());
        next.restart();
        assertNull(lifecycle.current());
    }

    @Test
    void terminalAuthenticationFailureClosesStartupWithoutRetry(@TempDir Path directory) throws Exception {
        var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone");
        var manager = new TestBootstrapManager();
        manager.failures.add(new AgeVerificationException("Complete Xbox age verification before retrying.", null));
        var lifecycle = new BroadcastLifecycle(config, manager.log, () -> manager,
            new SessionInfo("Host", "World", 1, 10, "localhost", 19132), generation -> {}, generation -> {}, false);
        try {
            lifecycle.restart();
            manager.clock.advance(Duration.ZERO);
            assertTrue(manager.isStopped());
            assertNull(lifecycle.current().readyManager());
            assertTrue(manager.log.messages.stream().anyMatch(message -> message.contains("Complete Xbox age verification")));
            assertNull(manager.clock.periodic);
            manager.clock.advance(Duration.ofMinutes(10));
            assertEquals(1, manager.attempts);
        } finally {
            lifecycle.stop();
        }
    }

    @Test
    void restartClosesThePreviousGenerationDatabaseBeforeOpeningItsReplacement(@TempDir Path directory) throws Exception {
        var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone");
        var cache = directory.resolve("cache").toString();
        var original = new FileStorageManager(cache, null);
        var oldHistory = original.playerHistory();
        oldHistory.lastSeen("123", Instant.EPOCH);
        var old = new TestBootstrapManager(original);
        var created = new ArrayList<TestBootstrapManager>();
        var lifecycle = new BroadcastLifecycle(config, old.log, () -> {
            TestBootstrapManager manager;
            if (created.isEmpty()) {
                manager = old;
            } else {
                assertThrows(IOException.class, () -> oldHistory.lastSeen("123"));
                manager = new TestBootstrapManager(new FileStorageManager(cache, null));
            }
            created.add(manager);
            return manager;
        }, new SessionInfo("Host", "World", 1, 10, "localhost", 19132), generation -> {}, generation -> {}, false);
        StorageManager.PlayerHistoryStorage replacement;
        try {
            lifecycle.restart();
            old.clock.advance(Duration.ZERO);
            lifecycle.restart();
            replacement = created.getLast().storageManager().playerHistory();
            assertEquals(Instant.EPOCH, replacement.lastSeen("123"));
        } finally {
            lifecycle.stop();
        }
        assertThrows(IOException.class, () -> replacement.lastSeen("123"));
    }

    @Test
    void failedManagerSetupLeavesNoCurrentGenerationAndCanBeRetried(@TempDir Path directory) throws Exception {
        var config = ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone");
        Path blocked = Files.writeString(directory.resolve("blocked-cache"), "preserve");
        Supplier<SessionManager> unavailable = () -> BroadcastLifecycle.createManager(
            new FileStorageManager(blocked.toString(), null), null, new TestLogger());
        var old = new TestBootstrapManager();
        var replacement = new TestBootstrapManager();
        var factories = new ArrayDeque<Supplier<SessionManager>>(List.of(unavailable, () -> old, unavailable, () -> replacement));
        var log = new TestLogger();
        var lifecycle = new BroadcastLifecycle(config, log, () -> factories.removeFirst().get(),
            new SessionInfo("Host", "World", 1, 10, "localhost", 19132), generation -> {}, generation -> {}, false);
        try {
            assertFalse(lifecycle.restart());
            assertNull(lifecycle.current());
            assertEquals("Failed to set up MCXboxBroadcast. Could not open cache directory " + blocked, log.messages.getFirst());

            assertTrue(lifecycle.restart());
            var retired = lifecycle.current();
            old.clock.advance(Duration.ZERO);
            assertSame(old, retired.readyManager());
            retired.updateDetails(details -> details.setHostName("Last known host"));

            assertFalse(lifecycle.restart());
            assertNull(lifecycle.current());
            assertNull(retired.readyManager());
            assertEquals(1, old.shutdowns);
            old.restart();
            assertEquals(1, factories.size());

            assertTrue(lifecycle.restart());
            replacement.clock.advance(Duration.ZERO);
            assertSame(replacement, lifecycle.current().readyManager());
            assertEquals("Last known host", replacement.sessionInfo().getHostName());
            lifecycle.stop();
            assertFalse(lifecycle.restart());
        } finally {
            lifecycle.stop();
        }
        assertEquals(1, replacement.shutdowns);
        assertEquals("preserve", Files.readString(blocked));
    }

    @Test
    void failedManagerConstructionClosesOpenedStorage(@TempDir Path directory) throws Exception {
        var storage = new FileStorageManager(directory.resolve("cache").toString(), null);
        String originalTimeout = System.getProperty("http.request.timeout");
        try {
            System.setProperty("http.request.timeout", "0");
            assertThrows(IllegalArgumentException.class, () -> BroadcastLifecycle.createManager(storage, null, new TestLogger()));
            assertThrows(IOException.class, () -> storage.playerHistory().lastSeen("123"));
        } finally {
            if (originalTimeout == null) {
                System.clearProperty("http.request.timeout");
            } else {
                System.setProperty("http.request.timeout", originalTimeout);
            }
            storage.close();
        }
    }

    @Test
    void emptyHostNameUsesGamertagOnlyAfterAuthentication() throws Exception {
        SessionInfo info = new SessionInfo("", "", 1, 10, "localhost", 19132);
        SessionManager manager = new SessionManager(null, null, new TestLogger()) {
            @Override
            public String getGamertag() {
                assertTrue(initialized, "The profile must be loaded before reading the gamertag");
                return "TestBroadcaster";
            }

            @Override
            protected boolean checkConnection() {
                return false;
            }

            @Override
            protected void writeSession() {
                fail("Writing to Xbox is disabled in this test");
            }
        };
        try {
            manager.sessionInfo = new ExpandedSessionInfo(null, "xuid", info);
            manager.updateSession(info);
            assertEquals("MCXboxBroadcast", manager.sessionInfo().getHostName());

            manager.initialized = true;
            manager.updateSession(info);
            assertEquals("TestBroadcaster", manager.sessionInfo().getHostName());
            assertEquals("", info.getHostName(), "The supplied MOTD remains independent of the fallback");
        } finally {
            manager.shutdown();
        }
    }

    private static final class TestBootstrapManager extends SessionManager {
        final TestLogger log = (TestLogger) logger();
        final TestClock clock = new TestClock();
        final ArrayDeque<Exception> failures = new ArrayDeque<>();
        int attempts;
        int writes;
        int shutdowns;
        boolean writable;

        TestBootstrapManager() {
            this(null);
        }

        TestBootstrapManager(StorageManager storage) {
            super(storage, null, new TestLogger());
        }

        @Override
        public boolean init(SessionInfo details, CoreConfig.FriendSyncConfig friendSync)
                throws SessionCreationException, SessionUpdateException {
            attempts++;
            Exception failure = failures.pollFirst();
            if (failure instanceof SessionCreationException creation) {
                throw creation;
            }
            if (failure instanceof SessionUpdateException update) {
                throw update;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            assertNull(failure);
            sessionInfo = new ExpandedSessionInfo("", "", details);
            initialized = true;
            return true;
        }

        @Override public ScheduledThreadPoolExecutor scheduledThread() { return clock; }
        @Override protected boolean checkConnection() { return writable; }
        @Override protected void writeSession() { writes++; }

        @Override
        public void shutdown() {
            shutdowns++;
            super.shutdown();
            clock.shutdownNow();
        }
    }

    @Test
    void remoteCloseStartsRecoveryImmediatelyAndPreservesPublication() {
        String id = session.getSessionId();
        String handle = session.sessionInfo.getHandleId();
        TestRta originalRta = session.rtas.getFirst();
        session.currentRelay().socket.close();
        assertEquals(1, session.relays.size(), "Transport callback must return before performing recovery");

        clock.advance(Duration.ZERO);

        assertEquals(2, session.relays.size());
        assertEquals(List.of(originalRta), session.rtas);
        assertEquals(1, session.publications);
        assertEquals(id, session.getSessionId());
        assertEquals(handle, session.sessionInfo.getHandleId());
        assertEquals(List.of(), session.writes);
        assertEquals(session.relays.getFirst().getLocalNetworkId(), session.currentRelay().getLocalNetworkId());
        assertTrue(session.checkConnection());
    }

    @Test
    void replacementRelaysInterleavedOffersWithTheSameConnectionId() throws Exception {
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var postedPaths = new LinkedBlockingQueue<String>();
        var offeredSdps = new LinkedBlockingQueue<String>();
        target.createContext("/v1/join", exchange -> {
            try (exchange) {
                if (exchange.getRequestMethod().equals("GET")) {
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    postedPaths.add(exchange.getRequestURI().getPath());
                    String sdp = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    offeredSdps.add(sdp);
                    byte[] body = ("v=0\r\ns=answer for " + sdp.split("\r\n")[1] + "\r\n").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/sdp");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        target.start();
        try {
            session.sessionInfo.setIp("127.0.0.1");
            session.sessionInfo.setPort(target.getAddress().getPort());
            session.currentRelay().socket.close();
            clock.advance(Duration.ZERO);
            TestRelay replacement = session.currentRelay();
            var outgoingAnswers = new LinkedBlockingQueue<String>();
            replacement.socket.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
                    if (message instanceof TextWebSocketFrame frame && frame.text().contains("CONNECTRESPONSE")) {
                        outgoingAnswers.add(frame.text());
                    }
                    ctx.write(message, promise);
                }
            });

            String firstSdp = "v=0\r\ns=first player\r\n";
            String secondSdp = "v=0\r\ns=second player\r\n";
            String firstCandidate = "candidate:1 1 UDP 10 192.0.2.1 19132 typ host";
            String secondCandidate = "candidate:2 1 UDP 10 192.0.2.2 19132 typ host";
            receiveSignal(replacement, "first", "CONNECTREQUEST 123 " + firstSdp);
            receiveSignal(replacement, "second", "CONNECTREQUEST 123 " + secondSdp);
            receiveSignal(replacement, "first", "CANDIDATEADD 123 " + firstCandidate);
            receiveSignal(replacement, "stranger", "CONNECTERROR 123 6");
            receiveSignal(replacement, "second", "CANDIDATEADD 123 " + secondCandidate);
            receiveSignal(replacement, "second", "CANDIDATEADD 123 candidate:3 1 UDP 10 2001:db8::1 19132 typ host");

            var expectedOffers = List.of(firstSdp + "a=" + firstCandidate + "\r\n", secondSdp + "a=" + secondCandidate + "\r\n");
            var expectedAnswers = Map.of("first", "CONNECTRESPONSE 123 v=0\r\ns=answer for s=first player\r\n",
                "second", "CONNECTRESPONSE 123 v=0\r\ns=answer for s=second player\r\n");
            var answers = new HashMap<String, String>();
            var actualOffers = new ArrayList<String>();
            for (int i = 0; i < 2; i++) {
                actualOffers.add(offeredSdps.poll(12, TimeUnit.SECONDS));
                String frame = outgoingAnswers.poll(5, TimeUnit.SECONDS);
                assertNotNull(frame, "Each sender should receive an answer");
                var directMessage = JsonParser.parseString(frame).getAsJsonObject().getAsJsonObject("params");
                var signal = JsonParser.parseString(directMessage.get("message").getAsString()).getAsJsonObject().getAsJsonObject("params");
                assertEquals(replacement.getLocalNetworkId(), signal.get("netherNetId").getAsString());
                assertNull(answers.put(directMessage.get("toPlayerId").getAsString(), signal.get("message").getAsString()));
            }
            assertTrue(actualOffers.containsAll(expectedOffers), actualOffers::toString);
            assertEquals(2, new HashSet<>(postedPaths).size(), "The target must see distinct HTTP network IDs");
            assertEquals(expectedAnswers, answers);
            assertEquals(1, session.rtas.size());
        } finally {
            target.stop(0);
        }
    }

    private static void receiveSignal(TestRelay relay, String sender, String signal) {
        String message = Constants.GSON.toJson(Map.of("method", "Signaling_WebRtc_v1_0", "jsonrpc", "2.0",
            "params", Map.of("message", signal)));
        String received = Constants.GSON.toJson(Map.of("method", "Signaling_ReceiveMessage_v1_0", "jsonrpc", "2.0", "id", 1,
            "params", Map.of("From", sender, "Message", message)));
        relay.socket.writeInbound(new TextWebSocketFrame(received));
    }

    @Test
    void resetAndWatchdogAndDuplicateNoticesShareOneAttempt() {
        TestRelay old = session.currentRelay();
        SocketException reset = new SocketException("Connection reset");
        old.socket.pipeline().fireExceptionCaught(reset);
        assertFalse(session.checkConnection());
        session.onNetherNetClosed(old, reset);
        clock.advance(Duration.ZERO);

        assertEquals(List.of(reset), old.failures);
        assertEquals(2, session.relays.size());
        session.onNetherNetClosed(old, new ClosedChannelException());
        clock.advance(Duration.ZERO);
        assertEquals(2, session.relays.size());
    }

    @Test
    void idleChannelIsRecoveredAndUnexpectedNonterminalErrorDoesNotRestart() {
        TestRelay relay = session.currentRelay();
        IllegalStateException programmingError = new IllegalStateException("test");
        relay.socket.pipeline().fireExceptionCaught(programmingError);
        clock.advance(Duration.ZERO);
        assertTrue(relay.socket.isActive());
        assertEquals(List.of(programmingError), session.log.errors);

        relay.socket.pipeline().fireUserEventTriggered(IdleStateEvent.FIRST_READER_IDLE_STATE_EVENT);
        clock.advance(Duration.ZERO);
        assertEquals(2, session.relays.size());
    }

    @Test
    void watchdogCanRecoverEvenWhenTransportCallbackIsMissed() {
        session.currentRelay().close();
        clock.advance(Duration.ZERO);
        assertEquals(1, session.relays.size(), "Intentional closes do not notify the owner");
        assertFalse(session.checkConnection());
        clock.advance(Duration.ZERO);
        assertEquals(2, session.relays.size());
        assertEquals(1, session.publications);
    }

    @Test
    void simultaneousFailuresUseOneFullRecreation() {
        session.currentRelay().socket.close();
        TestRta oldRta = session.rtas.getFirst();
        oldRta.open = false;
        session.onRtaClosed(oldRta, 1006, "closed");
        assertFalse(session.checkConnection());
        clock.advance(Duration.ZERO);

        assertEquals(2, session.rtas.size());
        assertEquals(2, session.relays.size());
        assertEquals(2, session.publications);
        assertTrue(session.checkConnection());
    }

    @Test
    void aFailedTargetedHandshakeFallsBackAndRestartsRenewalClock() {
        clock.advance(Duration.ofMinutes(89));
        session.relayFailure = new SocketException("Failed to negotiate TURN");
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);

        assertEquals(3, session.relays.size());
        assertFalse(session.relays.get(1).socket.isActive());
        assertEquals(2, session.publications);
        assertTrue(session.checkConnection());
        clock.advance(Duration.ofMinutes(1));
        assertEquals(2, session.rtas.size());
        clock.advance(Duration.ofMinutes(89));
        assertEquals(3, session.rtas.size());
        assertEquals(2, session.publications);
    }

    @Test
    void repeatedTargetedRecoveryKeepsOriginalRenewalDeadline() {
        clock.advance(Duration.ofMinutes(30));
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        clock.advance(Duration.ofMinutes(59));
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        assertEquals(3, session.relays.size());
        assertEquals(1, session.rtas.size());

        clock.advance(Duration.ofMinutes(1));
        assertEquals(2, session.rtas.size());
        assertEquals(3, session.relays.size());
        assertEquals(1, session.publications);
    }

    @Test
    void renewalBecomingDueDuringTargetedRecoveryIsRunImmediatelyAfterward() {
        clock.advance(Duration.ofMinutes(89));
        session.onNextRelayConnect = () -> clock.elapseDuringTask(Duration.ofMinutes(2));
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);

        assertEquals(2, session.relays.size());
        assertEquals(2, session.rtas.size());
        assertEquals(1, session.publications);
        assertTrue(session.writes.getFirst() instanceof JoinSessionRequest);
    }

    @Test
    void lateOldRtaCallbackDoesNotUndoRenewalAndNetherNetFailureDuringRenewalIsRepaired() {
        TestRta originalRta = session.rtas.getFirst();
        session.onNextWrite = () -> session.currentRelay().socket.close();
        clock.advance(Duration.ofMinutes(91));
        assertTrue(originalRta.retired);
        assertEquals(2, session.rtas.size());
        assertEquals(2, session.relays.size());
        assertEquals(1, session.publications);

        session.onRtaClosed(originalRta, 1006, "delayed");
        clock.advance(Duration.ZERO);
        assertEquals(2, session.rtas.size());
        assertTrue(session.checkConnection());
    }

    @Test
    void renewalHonorsRetryAfterAndRetainsHealthySockets() {
        TestRta originalRta = session.rtas.getFirst();
        session.nextRateLimit = "95";
        clock.advance(Duration.ofMinutes(90));
        assertTrue(originalRta.isOpen());
        assertTrue(session.rtas.get(1).retired);
        assertEquals(1, session.relays.size());

        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        assertEquals(2, session.relays.size(), "Xbox cooldown does not block transport-only recovery");

        clock.advance(Duration.ofSeconds(94));
        assertEquals(2, session.rtas.size());
        clock.advance(Duration.ofSeconds(1));
        assertEquals(3, session.rtas.size());
        assertTrue(originalRta.retired);
        assertEquals(2, session.relays.size());
    }

    @Test
    void skippedMembershipNotificationsCoalesceUntilCooldownAndRecoveryFinish() throws Exception {
        var response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.TOO_MANY_REQUESTS);
        response.headers().set("Retry-After", "12");
        session.relayFailure = new WebSocketClientHandshakeException("rate limited", response);
        assertThrows(SessionRateLimitException.class, () ->
            session.checkSessionApiRateLimit(new RateLimitedResponse("9"), "Xbox session membership"));
        TestRta active = session.rtas.getFirst();
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);

        for (int i = 0; i < 5; i++) {
            session.onRtaSessionChanged(active);
            clock.advance(Duration.ZERO);
        }
        clock.advance(Duration.ofSeconds(11));
        assertEquals(0, session.membershipReads);
        clock.advance(Duration.ofSeconds(1));
        assertEquals(1, session.membershipReads);
        assertSame(active, session.rtas.getLast());
        assertTrue(session.checkConnection());
    }

    @Test
    void membershipNoticeDuringRenewalReconcilesOnceAndIgnoresRetiredSocket() {
        TestRta previous = session.rtas.getFirst();
        session.onNextWrite = () -> session.onRtaSessionChanged(previous);
        clock.advance(Duration.ofMinutes(90));
        assertEquals(1, session.membershipReads);
        assertTrue(previous.retired);
        session.onRtaSessionChanged(previous);
        clock.advance(Duration.ZERO);
        assertEquals(1, session.membershipReads);
    }

    @Test
    void malformedRtaFramesDoNotPoisonLaterGoodFramesOrExposeTheirContents() {
        TestRta rta = session.rtas.getFirst();
        for (String frame : List.of("private-malformed-frame", "{}", "null", "[]", "[9]", "[1]",
            "[1.0,1,0,42,{}]", "[1,9,0,42,{\"ConnectionId\":\"private-wrong-sequence\"}]",
            "[1,1,2,42,{\"ConnectionId\":\"private-failed-subscribe\"}]", "[1,1,0,\"42\",{}]",
            "[1,1,0,42,{\"ConnectionId\":123}]", "[1,1,0,42,{\"ConnectionId\":\" not-usable \"}]")) {
            assertDoesNotThrow(() -> rta.onMessage(frame));
        }
        assertFalse(rta.getConnectionIdFuture().isDone());
        assertTrue(rta.sent.isEmpty());

        rta.onMessage("[1,1,0,42,{\"ConnectionId\":\"private-connection-id\"}]");
        assertEquals("private-connection-id", rta.getConnectionIdFuture().join());
        assertEquals(1, rta.sent.size());
        rta.onMessage("[1,2,0,43,null]");
        for (String frame : List.of("[3]", "[3,42,[]]", "[3,42,{\"ncid\":null}]", "[3,1,{\"ncid\":\"private-event\"}]",
            "[3,42.5,{\"ncid\":\"private-event\"}]", "[3,43,{\"ncid\":\"private-event\"}]", "[4,\"invalid\"]")) {
            rta.onMessage(frame);
        }
        clock.advance(Duration.ZERO);
        assertEquals(0, session.membershipReads);
        rta.onMessage("[3,42,{\"ncid\":\"private-event\"}]");
        rta.onMessage("[3,43,{\"NotificationType\":\"IncomingFriendRequestCountChanged\"}]");
        clock.advance(Duration.ZERO);
        assertEquals(1, session.membershipReads);
        assertEquals(1, session.friendNotices);
        rta.onMessage("[3,42,{\"shoulderTaps\":[]}]");
        rta.onMessage("[4]");
        clock.advance(Duration.ZERO);
        assertEquals(2, session.membershipReads);
        rta.onClose(1000, "private-close-reason", true);
        assertFalse(String.join("\n", session.log.messages).contains("private-"));
    }

    @Test
    void stagedRolloverRefreshesItsConnectionIfRenewalWinsTheRace() throws Exception {
        try (var manager = new TestPrimary(null)) {
            manager.xbox.add(200, roster(28));
            manager.xbox.add(201, roster(1));
            manager.xbox.add(429, "", "Retry-After", "5");
            manager.writeSession();
            manager.clock.advance(Duration.ZERO);
            String stagedPath = manager.xbox.requests.get(1).path();

            manager.sessionInfo.setConnectionId("renewed-connection");
            manager.sessionInfo.setHandleId(manager.sessionInfo.getHandleId());
            manager.xbox.add(200, roster(1));
            manager.xbox.add(201, "{\"id\":\"new-handle\"}");
            manager.xbox.add(200, roster(1));
            manager.clock.advance(Duration.ofSeconds(5));

            assertEquals(stagedPath, manager.xbox.requests.get(3).path());
            assertTrue(manager.xbox.requests.get(3).body().contains("renewed-connection"));
            assertEquals(stagedPath, manager.xbox.requests.get(5).path());
            assertEquals("renewed-connection", manager.publication().connectionId());
        }
    }

    @Test
    void unchangedRosterRetriesNonceWriteUntilValidAcknowledgement() throws Exception {
        try (var manager = new TestPrimary(null)) {
            String roster = roster(2);
            manager.xbox.add(200, roster);
            manager.xbox.add(500, "private-nonce-error");
            assertThrows(SessionUpdateException.class, manager::updateNonces);
            String firstNonce = manager.xbox.requests.get(1).nonce("101");
            assertTrue(firstNonce.matches("[a-f0-9]{16}"));

            manager.xbox.add(200, "{\"members\":{\"0\":{\"constants\":{\"system\":{\"xuid\":101}}}}}");
            assertThrows(SessionUpdateException.class, manager::updateNonces);
            assertEquals(3, manager.xbox.requests.size());

            manager.xbox.add(200, roster);
            manager.xbox.add(200, "{\"members\":null}");
            assertThrows(SessionUpdateException.class, manager::updateNonces);
            assertEquals(firstNonce, manager.xbox.requests.get(4).nonce("101"));

            manager.xbox.add(200, roster);
            manager.xbox.add(200, roster);
            manager.updateNonces();
            assertEquals(firstNonce, manager.xbox.requests.get(6).nonce("101"));
            manager.xbox.add(200, roster);
            manager.updateNonces();
            assertEquals(List.of("GET", "PUT", "GET", "GET", "PUT", "GET", "PUT", "GET"),
                manager.xbox.requests.stream().map(SentRequest::method).toList());
            assertFalse(String.join("\n", manager.log.messages).contains(firstNonce));
        }
    }

    @Test
    void rolloverRetainsCoherentParentUntilHandleConfirmationAndRetriesOldClose() throws Exception {
        try (var manager = new TestPrimary(null)) {
            var original = manager.publication();
            manager.xbox.add(200, roster(28));
            manager.xbox.add(201, roster(1));
            manager.xbox.add(429, "private-handle-response", "Retry-After", "7");
            manager.writeSession();
            manager.clock.advance(Duration.ZERO);

            String stagedId = manager.xbox.requests.get(1).path().replaceFirst(".*/", "");
            assertNotEquals(original.sessionId(), stagedId);
            assertEquals(stagedId, manager.xbox.requests.get(2).handleTarget());
            assertSame(original, manager.publication());
            manager.clock.advance(Duration.ofSeconds(6));
            assertEquals(3, manager.xbox.requests.size());

            manager.xbox.add(201, "{\"id\":\"new-handle\"}");
            manager.xbox.add(200, roster(1));
            manager.clock.advance(Duration.ofSeconds(1));
            assertEquals(stagedId, manager.xbox.requests.get(3).handleTarget());
            assertEquals(stagedId, manager.getSessionId());
            assertEquals("new-handle", manager.publication().handleId());
            assertEquals(original.connectionId(), manager.publication().connectionId());
            assertTrue(manager.xbox.requests.get(4).path().endsWith("/" + stagedId));
            manager.clock.advance(Duration.ofSeconds(29));
            assertEquals(5, manager.xbox.requests.size());

            manager.xbox.add(503, "private-close-response", "Retry-After", "9");
            manager.clock.advance(Duration.ofSeconds(1));
            assertTrue(manager.xbox.requests.get(5).path().endsWith("/" + original.sessionId()));
            manager.clock.advance(Duration.ofSeconds(8));
            assertEquals(6, manager.xbox.requests.size());
            manager.xbox.add(404, "private-close-response");
            manager.clock.advance(Duration.ofSeconds(1));
            assertEquals(manager.xbox.requests.get(5), manager.xbox.requests.get(6));
            assertFalse(String.join("\n", manager.log.messages).contains("private-"));
        }
    }

    @Test
    void childRetriesHandleAfterJoiningAndUsesOneParentSnapshotPerAttempt() throws Exception {
        try (var parent = new TestPrimary(null)) {
            XboxScript xbox = new XboxScript();
            var child = new SubSessionManager("child", parent, null, null, parent.log) {
                @Override public String getTokenHeader() { return "test-token"; }
                @Override long nanoTime() { return parent.clock.now; }
                @Override <T> HttpResponse<T> sendXboxRequest(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                    return xbox.send(request);
                }
            };
            try {
                child.initialized = true;
                var original = parent.publication();
                xbox.add(200, "{}");
                xbox.add(429, "private-child-response", "Retry-After", "8");
                child.queueParentRejoin();
                child.queueParentRejoin();
                parent.clock.advance(Duration.ZERO);
                assertEquals(original.sessionId(), xbox.requests.get(1).handleTarget());
                parent.clock.advance(Duration.ofSeconds(7));
                assertEquals(2, xbox.requests.size());

                xbox.add(201, "{\"id\":\"child-handle\"}");
                xbox.add(200, "{}");
                xbox.add(201, "{\"id\":\"new-child-handle\"}");
                xbox.onNextSend = () -> {
                    parent.sessionInfo.setConnectionId("new-connection");
                    parent.sessionInfo.publishReference("new-session", "new-handle");
                };
                parent.clock.advance(Duration.ofSeconds(1));
                assertEquals(original.sessionId(), xbox.requests.get(2).handleTarget());
                assertTrue(xbox.requests.get(3).path().endsWith("/new-handle/session"));
                assertTrue(xbox.requests.get(3).body().contains("new-connection"));
                assertEquals("new-session", xbox.requests.get(4).handleTarget());
                assertFalse(String.join("\n", parent.log.messages).contains("private-child-response"));
            } finally {
                child.shutdown();
            }
        }
    }

    @Test
    void handleValidationIsStatusFirstAndSessionDumpsAreSafeToShare(@TempDir Path directory) throws Exception {
        try (var manager = new TestPrimary(new AuthCacheFixture(directory))) {
            String sessionId = manager.getSessionId();
            manager.xbox.add(500, "private-non-json");
            assertTrue(assertThrows(SessionCreationException.class, () -> manager.createActivityHandle(sessionId))
                .getMessage().contains("status 500"));
            for (String body : List.of("null", "{}", "{\"id\":5}", "{\"id\":\" \"}", "{\"id\":\"../private-handle\"}")) {
                manager.xbox.add(201, body);
                assertThrows(SessionCreationException.class, () -> manager.createActivityHandle(sessionId));
            }
            manager.xbox.add(201, "{\"id\":\"private-handle\",\"connectionId\":\"private-connection\"}");
            assertEquals("private-handle", manager.createActivityHandle(sessionId));

            String roster = roster(2);
            String currentBody = roster.substring(0, roster.length() - 1) + ",\"private-nonces\":{\"101\":\"private-nonce\"}}";
            manager.xbox.add(200, currentBody);
            manager.dumpSession();
            manager.clock.advance(Duration.ZERO);
            String last = Files.readString(directory.resolve("lastSessionResponse.json"));
            String current = Files.readString(directory.resolve("currentSessionResponse.json"));
            assertEquals(201, JsonParser.parseString(last).getAsJsonObject().get("status").getAsInt());
            assertTrue(JsonParser.parseString(last).getAsJsonObject().get("handleConfirmed").getAsBoolean());
            assertEquals(2, JsonParser.parseString(current).getAsJsonObject().get("memberCount").getAsInt());
            assertFalse((last + current).contains("private-"));
            assertFalse(current.contains("101"));
        }
    }

    @Test
    void friendCountAndPresenceDescribeTheActualResponse() {
        try (var manager = new TestPrimary(null)) {
            manager.xbox.add(503, "{\"targetFriendCount\":5}");
            manager.xbox.add(200, "{}");
            manager.xbox.add(200, "{\"targetFriendCount\":\"0\"}");
            manager.xbox.add(200, "{\"targetFriendCount\":0}");
            assertEquals("unavailable", manager.friendCount());
            assertEquals("unavailable", manager.friendCount());
            assertEquals("unavailable", manager.friendCount());
            assertEquals("0/" + Constants.MAX_FRIENDS, manager.friendCount());

            manager.xbox.add(500, null);
            manager.updatePresence();
            assertTrue(manager.log.messages.contains("Retrying presence update in 300 seconds"));
            assertTrue(manager.log.messages.stream().noneMatch(message -> message.startsWith("Presence updated")));
            manager.xbox.add(200, null, "X-Heartbeat-After", "-2");
            manager.clock.advance(Duration.ofSeconds(300));
            assertEquals(Duration.ofSeconds(300), manager.clock.nextDelay());
            manager.xbox.add(200, null, "X-Heartbeat-After", "60");
            manager.clock.advance(Duration.ofSeconds(300));
            assertEquals(Duration.ofSeconds(60), manager.clock.nextDelay());
        }
    }

    @Test
    void rtaUpgradeExposesRetryAfterBeforeSubscription() throws Exception {
        TestRta rta = session.rtas.getFirst();
        var response = new HandshakeImpl1Server();
        response.setHttpStatus((short) 429);
        response.put("Retry-After", "75");
        assertEquals(HandshakeState.NOT_MATCHED,
            rta.getDraft().copyInstance().acceptHandshakeAsClient(new HandshakeImpl1Client(), response));
        var failure = assertThrows(CompletionException.class, () -> rta.getConnectionIdFuture().join());
        var limited = assertInstanceOf(SessionRateLimitException.class, failure.getCause());
        assertEquals(Duration.ofSeconds(75), limited.retryAfter());
    }

    @Test
    void signalingUpgradeRateLimitDelaysRetryWithoutRecreatingHealthyRta() {
        var response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.TOO_MANY_REQUESTS);
        response.headers().set("Retry-After", "12");
        session.relayFailure = new WebSocketClientHandshakeException("rate limited", response);
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        assertEquals(2, session.relays.size());
        assertEquals(1, session.rtas.size());
        assertFalse(session.checkConnection());
        clock.advance(Duration.ofSeconds(11));
        assertEquals(2, session.relays.size());
        clock.advance(Duration.ofSeconds(1));
        assertEquals(3, session.relays.size());
        assertEquals(1, session.rtas.size());
        assertTrue(session.checkConnection());
    }

    @Test
    void fullRecoveryDoesNotBypassRateLimitOnActivityPublication() {
        session.publicationRateLimit = "95";
        TestRta oldRta = session.rtas.getFirst();
        oldRta.open = false;
        session.onRtaClosed(oldRta, 1006, "closed");
        clock.advance(Duration.ZERO);
        assertEquals(2, session.publications);
        assertTrue(session.rtas.getLast().retired);
        assertEquals(Duration.ofSeconds(95), clock.nextDelay());
        assertFalse(session.checkConnection());
        clock.advance(Duration.ofSeconds(94));
        assertEquals(2, session.publications);
        clock.advance(Duration.ofSeconds(1));
        assertEquals(3, session.publications);
        assertTrue(session.checkConnection());
    }

    @Test
    void changedMessagingIdWritesOnlySupportedConnections() {
        session.messagingId = "different-pmid";
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);

        String data = Constants.GSON.toJson(session.writes.getFirst());
        String networkId = session.sessionInfo.getNetherNetId().toString();
        assertEquals("""
            {"properties":{"custom":{"SupportedConnections":[{"ConnectionType":%d,"HostIpAddress":"","HostPort":0,"NetherNetId":%s,"PmsgId":"different-pmid"}]}}}
            """.formatted(Constants.ConnectionTypeJsonRpc, networkId).strip(), data);
        assertEquals("different-pmid", session.sessionInfo.getPmsgId());
        assertEquals(1, session.rtas.size());
        assertEquals(1, session.publications);
    }

    @Test
    void failedPublicationRetriesWithExponentialJitterAndResetsAfterStability() {
        session.failPublication = true;
        TestRta oldRta = session.rtas.getFirst();
        oldRta.open = false;
        session.onRtaClosed(oldRta, 1006, "closed");
        clock.advance(Duration.ZERO);

        for (long minimum : List.of(2, 4, 8, 16, 32, 45, 45)) {
            Duration delay = clock.nextDelay();
            assertTrue(delay.compareTo(Duration.ofSeconds(minimum)) >= 0, () -> "retry too early: " + delay);
            long maximum = minimum == 45 ? 60_000 : minimum * 1_250;
            assertTrue(delay.compareTo(Duration.ofMillis(maximum)) <= 0, () -> "retry too late: " + delay);
            assertFalse(session.checkConnection());
            clock.advance(delay);
        }

        session.failPublication = false;
        clock.advance(clock.nextDelay());
        clock.advance(Duration.ofMinutes(1));
        int attempts = session.relays.size();
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        assertEquals(attempts + 1, session.relays.size());
        assertTrue(session.checkConnection());
    }

    @Test
    void aRapidlyFailingReplacementEscalatesToFullRecreation() {
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        assertEquals(1, session.rtas.size());
        clock.advance(clock.nextDelay());
        assertEquals(2, session.rtas.size());
        assertEquals(2, session.publications);
    }

    @Test
    void shutdownCancelsQueuedRetryAndSuppressesCloseNotices() {
        session.failPublication = true;
        session.rtas.getFirst().open = false;
        session.currentRelay().socket.close();
        clock.advance(Duration.ZERO);
        int attempts = session.relays.size();
        session.shutdown();
        clock.advance(Duration.ofHours(3));
        assertEquals(attempts, session.relays.size());
        assertTrue(session.relays.stream().noneMatch(HttpRelaySignaling::isActive));
    }

    @Test
    void shutdownInterruptsAnActiveRecoveryAndClosesItsCandidate() throws Exception {
        try (var worker = new ScheduledThreadPoolExecutor(2)) {
            TestSession live = new TestSession(worker);
            CountDownLatch started = new CountDownLatch(1);
            live.createSession(false);
            live.startLifecycle();
            live.onNextRelayConnect = () -> started.countDown();
            live.blockRelay = true;
            live.currentRelay().socket.close();
            try {
                assertTrue(started.await(1, TimeUnit.SECONDS), "Recovery should begin within one second of close");
                assertTimeoutPreemptively(Duration.ofSeconds(2), live::shutdown);
                assertEquals(2, live.relays.size());
                assertTrue(live.relays.stream().noneMatch(HttpRelaySignaling::isActive));
                assertEquals(1, live.publications);
            } finally {
                live.shutdown();
                live.relays.forEach(relay -> relay.socket.finishAndReleaseAll());
                worker.shutdownNow();
            }
        }
    }

    private static String roster(int members) {
        var roster = new HashMap<String, Object>();
        for (int i = 0; i < members; i++) {
            roster.put(Integer.toString(i), Map.of("constants", Map.of("system", Map.of("xuid", Integer.toString(100 + i)))));
        }
        return Constants.GSON.toJson(Map.of("members", roster));
    }

    @Test
    void concurrentAddsReserveOneLoginAndWaitForInitialization(@TempDir Path directory) throws Exception {
        var gate = new LoginBarrier();
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> {
                child.completeLogin("cache");
                gate.block();
            });
            var start = new CyclicBarrier(2);
            var first = new FutureTask<>(() -> {
                start.await(3, TimeUnit.SECONDS);
                manager.addSubSession("account");
                return null;
            });
            var second = new FutureTask<>(() -> {
                start.await(3, TimeUnit.SECONDS);
                manager.addSubSession("account");
                return null;
            });
            new Thread(first).start();
            new Thread(second).start();
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
            assertEquals(1, manager.logins.tasks.size());

            Thread login = manager.startLogin();
            try {
                assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
                assertTrue(manager.activeSubSessions().isEmpty());
                assertNull(manager.storageManager().subSessions());
            } finally {
                gate.release.countDown();
                joinLogin(login);
            }
            assertSame(manager.children.getFirst(), manager.activeSubSessions().get("account"));
            assertEquals("[\"account\"]", manager.storageManager().subSessions());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removedLoginCannotAffectItsReplacement(boolean lateFailure, @TempDir Path directory) throws Exception {
        var old = new LoginBarrier();
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> {
                child.completeLogin("abandoned cache");
                old.block();
                if (lateFailure) {
                    throw new SessionCreationException("Late failure");
                }
            });
            manager.inits.add(child -> child.completeLogin("replacement cache"));
            manager.addSubSession("account");
            Thread login = manager.startLogin();
            try {
                assertTrue(old.entered.await(3, TimeUnit.SECONDS));
                manager.removeSubSession("account");
                manager.clock.advance(Duration.ZERO);
                assertTrue(old.interrupted.await(3, TimeUnit.SECONDS));
                assertEquals("", manager.storageManager().subSession("account").cache());

                manager.addSubSession("account");
                manager.logins.advance(Duration.ZERO);
                assertSame(manager.children.getLast(), manager.activeSubSessions().get("account"));
            } finally {
                old.release.countDown();
                joinLogin(login);
            }
            assertTrue(manager.children.getFirst().isStopped());
            assertSame(manager.children.getLast(), manager.activeSubSessions().get("account"));
            assertEquals("[\"account\"]", manager.storageManager().subSessions());
            assertEquals("replacement cache", manager.storageManager().subSession("account").cache());
        }
    }

    @Test
    void incompleteRemovalBlocksReAddUntilCleanupSucceedsAfterRestart(@TempDir Path directory) throws Exception {
        String id = ".Legacy-Account_2.7";
        Path account = directory.resolve("cache").resolve(id);
        Path authCache = account.resolve("cache.json");
        Path blocked = account.resolve("lastSessionResponse.json");
        Path unrelated = account.resolve("notes.txt");
        AccountChild retired;
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> child.completeLogin("old auth"));
            manager.addSubSession(id);
            manager.logins.advance(Duration.ZERO);
            retired = manager.children.getFirst();
            Files.createDirectory(blocked);
            Files.writeString(unrelated, "preserve");

            manager.removeSubSession(id);
            manager.clock.advance(Duration.ZERO);
            var log = (TestLogger) manager.logger();
            assertTrue(log.messages.contains("Failed to remove sub-session " + id));
            assertEquals("[]", manager.storageManager().subSessions());
            assertTrue(manager.activeSubSessions().isEmpty());
            assertTrue(retired.isStopped());
            assertThrows(AuthenticationCancelledException.class, retired::getAuthManager);
            assertThrows(IOException.class, () -> retired.storageManager().cache("late auth"));
            assertFalse(Files.exists(authCache));
        }

        try (var manager = new AccountPrimary(directory)) {
            manager.addSubSession(id);
            assertTrue(manager.logins.tasks.isEmpty());
            assertTrue(((TestLogger) manager.logger()).messages.stream()
                .anyMatch(message -> message.startsWith("Cleanup is pending for sub-session " + id)));

            Files.delete(blocked);
            manager.removeSubSession(id);
            manager.clock.advance(Duration.ZERO);
            assertTrue(((TestLogger) manager.logger()).messages.contains("Removed sub-session with ID " + id));
            assertEquals("preserve", Files.readString(unrelated));

            manager.inits.add(child -> {
                assertEquals("", child.storageManager().cache());
                child.completeLogin("new auth");
            });
            manager.addSubSession(id);
            manager.logins.advance(Duration.ZERO);
            assertSame(manager.children.getFirst(), manager.activeSubSessions().get(id));
            assertThrows(IOException.class, () -> retired.storageManager().cache("late auth"));
            assertEquals("new auth", Files.readString(authCache));
            assertEquals("preserve", Files.readString(unrelated));
        }
    }

    @Test
    void failedSavedIdWriteLeavesNoVisibleAccountOrAbandonedCache(@TempDir Path directory) throws Exception {
        var storage = new AuthCacheFixture(directory.resolve("cache"));
        try (var manager = new AccountPrimary(storage)) {
            manager.loadSubSessions(ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone").friendSync());
            manager.inits.add(child -> {
                child.completeLogin("abandoned cache");
                storage.failCommit();
            });
            manager.addSubSession("account");
            manager.logins.advance(Duration.ZERO);

            assertTrue(manager.activeSubSessions().isEmpty());
            assertTrue(manager.children.getFirst().isStopped());
            assertTrue(manager.clock.tasks.stream().allMatch(TestClock.TestTask::isCancelled));
            assertNull(storage.subSessions());
            assertEquals("", storage.subSession("account").cache());
        }
    }

    @Test
    void returningWithoutReadinessCannotSaveOrPublishAChild(@TempDir Path directory) throws Exception {
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> child.storageManager().cache("abandoned cache"));
            manager.addSubSession("account");
            manager.logins.advance(Duration.ZERO);

            assertTrue(manager.activeSubSessions().isEmpty());
            assertTrue(manager.children.getFirst().isStopped());
            assertNull(manager.storageManager().subSessions());
            assertEquals("", manager.storageManager().subSession("account").cache());
        }
    }

    @Test
    void savedLoginRetryKeepsCacheAndRemovalCancelsItsReservation(@TempDir Path directory) throws Exception {
        try (var manager = new AccountPrimary(directory)) {
            StorageManager storage = manager.storageManager();
            storage.subSessions("[\"removed\",\"kept\"]");
            for (int i = 0; i < 2; i++) {
                manager.inits.add(child -> {
                    child.completeLogin("saved cache");
                    throw new SessionCreationException("Scripted login failure");
                });
            }
            manager.inits.add(child -> {
                assertEquals("saved cache", child.storageManager().cache());
                child.completeLogin("relogged cache");
            });
            manager.loadSubSessions(ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone").friendSync());
            manager.logins.advance(Duration.ZERO);
            assertTrue(manager.activeSubSessions().isEmpty());
            assertTrue(manager.children.stream().allMatch(SessionManagerCore::isStopped));
            assertEquals("saved cache", storage.subSession("removed").cache());
            var staleRetry = manager.clock.tasks.stream().filter(task -> !task.isCancelled())
                .min(Comparator.comparingLong(task -> task.sequence)).orElseThrow();

            manager.clock.advance(Duration.ofSeconds(29));
            assertTrue(manager.logins.tasks.isEmpty());
            manager.removeSubSession("removed");
            manager.clock.advance(Duration.ZERO);
            assertTrue(staleRetry.isCancelled());
            staleRetry.command.run();
            assertTrue(manager.logins.tasks.isEmpty());
            assertEquals("[\"kept\"]", storage.subSessions());
            assertEquals("", storage.subSession("removed").cache());

            manager.clock.advance(Duration.ofSeconds(1));
            manager.logins.advance(Duration.ZERO);
            assertEquals(List.of("kept"), List.copyOf(manager.activeSubSessions().keySet()));
            assertEquals("relogged cache", storage.subSession("kept").cache());
            manager.shutdown();
            assertEquals("[\"kept\"]", storage.subSessions());
            assertEquals("relogged cache", storage.subSession("kept").cache());
        }
    }

    @Test
    void removalCancelsPresenceAndFriendWorkWhileSiblingUsesSharedScheduler(@TempDir Path directory) throws Exception {
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> child.completeLogin("removed"));
            manager.addSubSession("removed");
            manager.logins.advance(Duration.ZERO);
            var removed = manager.children.getFirst();
            removed.friendManager().add("123", "Queued");
            var ownedJobs = List.copyOf(manager.clock.tasks);
            assertEquals(4, ownedJobs.size(), "Presence, initial friend check, poll and mutation");

            manager.inits.add(child -> child.completeLogin("kept"));
            manager.addSubSession("kept");
            manager.logins.advance(Duration.ZERO);
            var kept = manager.children.getLast();
            manager.removeSubSession("removed");
            var removal = manager.clock.tasks.stream().max(Comparator.comparingLong(task -> task.sequence)).orElseThrow();
            manager.clock.tasks.remove(removal);
            removal.command.run();

            assertTrue(ownedJobs.stream().allMatch(TestClock.TestTask::isCancelled));
            ownedJobs.forEach(job -> job.command.run());
            assertFalse(manager.clock.isShutdown());
            manager.clock.advance(Duration.ofSeconds(60));
            assertEquals(0, removed.friendPolls);
            assertEquals(1, removed.presences);
            assertEquals(2, kept.friendPolls);
            assertSame(kept, manager.activeSubSessions().get("kept"));
        }
    }

    @Test
    void subSessionUsesOneParentPublicationPerJoin(@TempDir Path directory) throws Exception {
        try (var manager = new AccountPrimary(directory)) {
            manager.sessionInfo = new ExpandedSessionInfo("old-connection", "100",
                new SessionInfo("Host", "World", 1, 10, "localhost", 19132));
            manager.sessionInfo.publishReference("old-session", "old-handle");
            manager.inits.add(child -> child.completeLogin("cache"));
            manager.addSubSession("account");
            manager.logins.advance(Duration.ZERO);
            var child = manager.children.getFirst();
            child.xbox.onNextSend = () -> {
                manager.sessionInfo.setConnectionId("new-connection");
                manager.sessionInfo.publishReference("new-session", "new-handle");
            };
            for (int i = 0; i < 2; i++) {
                child.xbox.add(200, "{}");
                child.xbox.add(201, "{\"id\":\"child-handle\"}");
            }
            manager.clock.advance(Duration.ZERO);
            assertTrue(child.xbox.requests.get(0).path().contains("old-handle"));
            assertTrue(child.xbox.requests.get(0).body().contains("old-connection"));
            assertEquals("old-session", child.xbox.requests.get(1).handleTarget());
            assertTrue(child.xbox.requests.get(2).path().contains("new-handle"));
            assertTrue(child.xbox.requests.get(2).body().contains("new-connection"));
            assertEquals("new-session", child.xbox.requests.get(3).handleTarget());
        }
    }

    @Test
    void idleAccountShutdownIsIdempotent(@TempDir Path directory) throws Exception {
        var manager = new AccountPrimary(directory);
        manager.shutdown();
        manager.shutdown();
        assertTrue(manager.clock.isShutdown());
        assertTrue(manager.logins.isShutdown());
        assertTrue(manager.activeSubSessions().isEmpty());
    }

    @Test
    void shutdownCancelsRunningLoginAndPendingAccountJobs(@TempDir Path directory) throws Exception {
        var gate = new LoginBarrier();
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> child.completeLogin("saved cache"));
            manager.addSubSession("saved");
            manager.logins.advance(Duration.ZERO);
            var saved = manager.children.getFirst();
            saved.friendManager().remove("123", "Queued");

            manager.inits.add(child -> {
                child.completeLogin("abandoned cache");
                gate.block();
            });
            manager.addSubSession("abandoned");
            Thread login = manager.startLogin();
            try {
                assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofSeconds(3), manager::shutdown);
                assertTrue(gate.interrupted.await(3, TimeUnit.SECONDS));
                assertTrue(manager.clock.tasks.stream().allMatch(TestClock.TestTask::isCancelled));
            } finally {
                gate.release.countDown();
                joinLogin(login);
            }
            assertTrue(manager.activeSubSessions().isEmpty());
            assertEquals("[\"saved\"]", manager.storageManager().subSessions());
            assertEquals("", manager.storageManager().subSession("abandoned").cache());
            assertEquals("saved cache", manager.storageManager().subSession("saved").cache());
        }
    }

    @Test
    void shutdownInterruptsInFlightChildPresence(@TempDir Path directory) throws Exception {
        try (var manager = new AccountPrimary(directory)) {
            manager.inits.add(child -> child.completeLogin("saved cache"));
            manager.addSubSession("saved");
            manager.logins.advance(Duration.ZERO);
            var child = manager.children.getFirst();
            var entered = new CountDownLatch(1);
            var interrupted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            child.onPresence = () -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            };
            var heartbeat = manager.clock.tasks.stream().max(Comparator.comparingLong(task -> task.deadline)).orElseThrow();
            Thread runner = new Thread(heartbeat, "Test account heartbeat");
            runner.setDaemon(true);
            runner.start();
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofSeconds(3), manager::shutdown);
                assertTrue(interrupted.await(3, TimeUnit.SECONDS));
                assertTrue(heartbeat.isCancelled());
                assertTrue(manager.activeSubSessions().isEmpty());
            } finally {
                release.countDown();
                runner.join(3_000);
            }
            assertFalse(runner.isAlive());
        }
    }

    private static void joinLogin(Thread thread) throws InterruptedException {
        thread.join(3_000);
        assertFalse(thread.isAlive(), "Login did not finish");
    }

    private static final class LoginBarrier {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);

        void block() throws SessionCreationException {
            entered.countDown();
            while (true) {
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new SessionCreationException("Test login was not released");
                    }
                    return;
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
            }
        }
    }

    @FunctionalInterface
    private interface AccountInit {
        void run(AccountChild child) throws IOException, SessionCreationException;
    }

    private static final class AccountPrimary extends SessionManager implements AutoCloseable {
        final TestClock clock;
        final TestClock logins;
        final ArrayDeque<AccountInit> inits = new ArrayDeque<>();
        final List<AccountChild> children = new ArrayList<>();

        AccountPrimary(Path directory) throws Exception {
            this(new AuthCacheFixture(directory.resolve("cache")));
            loadSubSessions(ConfigLoader.loadConfig(directory.resolve("config.yml").toFile(), "Standalone").friendSync());
        }

        AccountPrimary(StorageManager storage) {
            this(storage, new TestClock(), new TestClock());
        }

        private AccountPrimary(StorageManager storage, TestClock clock, TestClock logins) {
            super(storage, null, new TestLogger(), clock, logins);
            this.clock = clock;
            this.logins = logins;
        }

        @Override SubSessionManager createSubSession(String id, StorageManager storage) {
            var child = new AccountChild(id, this, storage, inits.remove());
            children.add(child);
            return child;
        }

        Thread startLogin() {
            Thread login = new Thread(logins.tasks.remove().command, "Test account login");
            login.setDaemon(true);
            login.start();
            return login;
        }

        @Override public void close() { shutdown(); }
    }

    private static final class AccountChild extends SubSessionManager {
        final AccountInit init;
        final XboxScript xbox = new XboxScript();
        final FriendManager friends;
        Runnable onPresence = () -> {};
        int friendPolls;
        int presences;

        AccountChild(String id, SessionManager parent, StorageManager storage, AccountInit init) {
            super(id, parent, storage, null, parent.logger());
            this.init = init;
            friends = new FriendManager(null, logger, this) {
                @Override public void acceptPendingFriendRequests() { friendPolls++; }
            };
        }

        @Override public void init() throws SessionCreationException {
            try {
                init.run(this);
            } catch (IOException e) {
                throw new SessionCreationException("Test cache failure", e);
            }
        }

        void completeLogin(String cache) throws IOException {
            storageManager().cache(cache);
            initialized = true;
            updatePresence();
        }

        @Override public FriendManager friendManager() { return friends; }
        @Override public String getXuid() { return "101"; }
        @Override public String getTokenHeader() { return "test-token"; }

        @Override
        @SuppressWarnings("unchecked")
        <T> HttpResponse<T> sendXboxRequest(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            if (request.uri().toString().equals(Constants.USER_PRESENCE.formatted(getXuid()))) {
                presences++;
                onPresence.run();
                return (HttpResponse<T>) new XboxReply(200, "", HttpHeaders.of(Map.of(), (key, value) -> true));
            }
            return xbox.send(request);
        }
    }

    private static final class TestPrimary extends SessionManager implements AutoCloseable {
        final TestClock clock = new TestClock();
        final XboxScript xbox = new XboxScript();
        final TestLogger log = (TestLogger) logger;

        TestPrimary(StorageManager storage) {
            super(storage, null, new TestLogger());
            sessionInfo = new ExpandedSessionInfo("connection", "100", new SessionInfo("Test", "World", 1, 10, "localhost", 19132));
            sessionInfo.publishReference("old-session", "old-handle");
            initialized = true;
        }

        @Override public TestClock scheduledThread() { return clock; }
        @Override public String getTokenHeader() { return "test-token"; }
        @Override public String getXuid() { return "100"; }
        @Override protected boolean checkConnection() { return initialized; }
        @Override long nanoTime() { return clock.now; }
        @Override <T> HttpResponse<T> sendXboxRequest(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return xbox.send(request);
        }

        @Override
        public void close() {
            shutdown();
            clock.shutdownNow();
        }
    }

    record SentRequest(String method, String path, String body) {
        String handleTarget() {
            return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("sessionRef").get("name").getAsString();
        }

        String nonce(String xuid) {
            return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("properties").getAsJsonObject("custom")
                .getAsJsonObject("nonces").get(xuid).getAsString();
        }
    }

    static final class XboxScript {
        final ArrayDeque<XboxReply> replies = new ArrayDeque<>();
        final List<SentRequest> requests = new ArrayList<>();
        Runnable onNextSend = () -> {};

        void add(int status, String body) {
            replies.add(new XboxReply(status, body, HttpHeaders.of(Map.of(), (key, value) -> true)));
        }

        void add(int status, String body, String header, String value) {
            replies.add(new XboxReply(status, body, HttpHeaders.of(Map.of(header, List.of(value)), (key, values) -> true)));
        }

        @SuppressWarnings("unchecked")
        <T> HttpResponse<T> send(HttpRequest request) {
            requests.add(new SentRequest(request.method(), request.uri().getPath(), requestBody(request)));
            Runnable callback = onNextSend;
            onNextSend = () -> {};
            callback.run();
            assertFalse(replies.isEmpty(), "Unexpected Xbox request " + request.method() + " " + request.uri());
            return (HttpResponse<T>) replies.remove();
        }

        private static String requestBody(HttpRequest request) {
            if (request.bodyPublisher().isEmpty()) {
                return "";
            }
            var body = new CompletableFuture<String>();
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ByteBuffer buffer) {
                    byte[] chunk = new byte[buffer.remaining()];
                    buffer.get(chunk);
                    bytes.writeBytes(chunk);
                }
                @Override public void onError(Throwable error) { body.completeExceptionally(error); }
                @Override public void onComplete() { body.complete(bytes.toString(StandardCharsets.UTF_8)); }
            });
            return body.join();
        }
    }

    private record XboxReply(int statusCode, String body, HttpHeaders headers) implements HttpResponse<String> {
        @Override public HttpRequest request() { throw new UnsupportedOperationException(); }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { throw new UnsupportedOperationException(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static final class TestSession extends SessionManagerCore {
        final List<TestRta> rtas = new ArrayList<>();
        final List<TestRelay> relays = new ArrayList<>();
        final List<Object> writes = new ArrayList<>();
        final TestLogger log;
        final ScheduledThreadPoolExecutor worker;
        int publications;
        int membershipReads;
        int friendNotices;
        boolean failPublication;
        boolean blockRelay;
        String messagingId = "initial-pmid";
        String nextRateLimit;
        String publicationRateLimit;
        Throwable relayFailure;
        Runnable onNextRelayConnect = () -> {};
        Runnable onNextWrite = () -> {};
        GalleryManager gallery;

        TestSession(ScheduledThreadPoolExecutor worker) {
            this(worker, null);
        }

        TestSession(ScheduledThreadPoolExecutor worker, StorageManager storage) {
            super(storage, null, new TestLogger());
            this.log = (TestLogger) logger;
            this.worker = worker;
            this.sessionInfo = new ExpandedSessionInfo(null, getXuid(), new SessionInfo("Test", "World", 1, 10, "localhost", 19132));
        }

        TestRelay currentRelay() { return relays.getLast(); }
        @Override public GalleryManager galleryManager() { return gallery == null ? super.galleryManager() : gallery; }
        @Override public ScheduledThreadPoolExecutor scheduledThread() { return worker; }
        @Override public String getXuid() { return "xuid"; }
        @Override public String getSessionId() { return sessionInfo.getSessionId(); }
        @Override protected boolean handleFriendship() { return false; }
        @Override protected void writeSession() { fail("Real Xbox writes are disabled in lifecycle tests"); }
        @Override public void updateNonces() { membershipReads++; }
        @Override void onRtaFriendChanged(RtaWebsocketClient websocket) { friendNotices++; }
        @Override long nanoTime() { return worker instanceof TestClock clock ? clock.now : super.nanoTime(); }

        @Override
        protected void publishSession() throws SessionUpdateException {
            publications++;
            if (publicationRateLimit != null) {
                String retryAfter = publicationRateLimit;
                publicationRateLimit = null;
                checkSessionApiRateLimit(new RateLimitedResponse(retryAfter), "Xbox activity handle creation");
            }
            if (failPublication) {
                throw new SessionUpdateException("Xbox publication failed");
            }
            sessionInfo.setHandleId("handle-" + publications);
        }

        @Override
        protected String updateSessionInternal(String url, Object data) throws SessionUpdateException {
            writes.add(data);
            onNextWrite.run();
            onNextWrite = () -> {};
            if (nextRateLimit != null) {
                String retryAfter = nextRateLimit;
                nextRateLimit = null;
                checkSessionApiRateLimit(new RateLimitedResponse(retryAfter), "Xbox session write");
            }
            return "{}";
        }

        @Override
        RtaWebsocketClient connectRtaWebsocket() throws SessionUpdateException {
            ensureSessionApiReady();
            TestRta client = new TestRta(this, "id-" + rtas.size());
            rtas.add(client);
            return client;
        }

        @Override
        MinecraftSession signalingCredentials() {
            String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"pmid\":\"" + messagingId + "\"}").getBytes(StandardCharsets.UTF_8));
            return new MinecraftSession(Long.MAX_VALUE, "MCToken e30." + payload + ".YQ");
        }

        @Override
        protected HttpRelaySignaling newRelay(long netherNetId, String authorization,
                                             BiConsumer<HttpRelaySignaling, Throwable> disconnectListener) {
            TestRelay relay = new TestRelay(this, netherNetId, authorization, relayFailure, blockRelay, onNextRelayConnect,
                disconnectListener, new ArrayList<>());
            relays.add(relay);
            relayFailure = null;
            onNextRelayConnect = () -> {};
            return relay;
        }
    }

    private static final class TestRelay extends HttpRelaySignaling {
        final List<Throwable> failures;
        final EmbeddedChannel socket = new EmbeddedChannel(this);
        final Throwable connectFailure;
        final boolean block;
        final Runnable onConnect;

        TestRelay(TestSession manager, long networkId, String authorization, Throwable connectFailure, boolean block, Runnable onConnect,
                  BiConsumer<HttpRelaySignaling, Throwable> disconnectListener, List<Throwable> failures) {
            super(networkId, authorization, new InetSocketAddress(manager.sessionInfo.getIp(), manager.sessionInfo.getPort()), null, false, manager.logger,
                (relay, cause) -> {
                    failures.add(cause);
                    disconnectListener.accept(relay, cause);
                });
            this.channel = socket;
            this.failures = failures;
            this.connectFailure = connectFailure;
            this.block = block;
            this.onConnect = onConnect;
        }

        @Override
        public CompletableFuture<List<IceServerInfo>> connect(SocketAddress address) {
            onConnect.run();
            if (block) {
                return new CompletableFuture<>();
            }
            if (connectFailure != null) {
                return CompletableFuture.failedFuture(connectFailure);
            }
            return CompletableFuture.completedFuture(List.of());
        }
    }

    private static final class TestRta extends RtaWebsocketClient {
        final String id;
        final List<String> sent = new ArrayList<>();
        boolean open = true;
        boolean retired;

        TestRta(TestSession session, String id) {
            super(session, "fake-token");
            this.id = id;
        }

        @Override public String getConnectionId() { return id; }
        @Override public boolean isOpen() { return open; }
        @Override public void send(String message) { sent.add(message); }
        @Override void retire() { open = false; retired = true; }
    }

    static final class TestClock extends ScheduledThreadPoolExecutor {
        final PriorityQueue<TestTask> tasks = new PriorityQueue<>(Comparator.comparingLong((TestTask task) -> task.deadline)
            .thenComparingLong(task -> task.sequence));
        long now;
        long sequence;
        Runnable periodic;

        TestClock() { super(1); }

        @Override public void execute(Runnable runnable) { schedule(runnable, 0, TimeUnit.NANOSECONDS); }

        @Override
        public ScheduledFuture<?> schedule(Runnable runnable, long delay, TimeUnit unit) {
            var task = new TestTask(runnable, now + unit.toNanos(delay), sequence++);
            tasks.add(task);
            return task;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            periodic = command;
            return schedule(command, initialDelay, unit);
        }

        Duration nextDelay() {
            tasks.removeIf(TestTask::isCancelled);
            return Duration.ofNanos(tasks.element().deadline - now);
        }

        void advance(Duration duration) {
            long until = now + duration.toNanos();
            while (!tasks.isEmpty() && tasks.element().deadline <= Math.max(until, now)) {
                TestTask task = tasks.remove();
                if (!task.isCancelled()) {
                    now = Math.max(now, task.deadline);
                    task.command.run();
                }
            }
            now = Math.max(until, now);
        }

        void elapseDuringTask(Duration duration) { now += duration.toNanos(); }

        final class TestTask extends FutureTask<Void> implements ScheduledFuture<Void> {
            final Runnable command;
            final long deadline;
            final long sequence;

            TestTask(Runnable runnable, long deadline, long sequence) {
                super(runnable, null);
                this.command = runnable;
                this.deadline = deadline;
                this.sequence = sequence;
            }

            @Override public long getDelay(TimeUnit unit) { return unit.convert(deadline - now, TimeUnit.NANOSECONDS); }
            @Override public int compareTo(Delayed other) { return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS)); }
        }
    }

    private record RateLimitedResponse(String retryAfter) implements HttpResponse<Void> {
        @Override public int statusCode() { return 429; }
        @Override public HttpRequest request() { throw new UnsupportedOperationException(); }
        @Override public Optional<HttpResponse<Void>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of("Retry-After", List.of(retryAfter)), (key, value) -> true); }
        @Override public Void body() { return null; }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { throw new UnsupportedOperationException(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    static final class TestLogger implements Logger {
        final List<Throwable> errors = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        @Override public void info(String message) { messages.add(message); }
        @Override public void warn(String message) { messages.add(message); }
        @Override public void error(String message) { messages.add(message); }
        @Override public void error(String message, Throwable ex) { messages.add(message); errors.add(ex); }
        @Override public void debug(String message) { messages.add(message); }
        @Override public Logger prefixed(String prefixString) { return this; }
    }
}
