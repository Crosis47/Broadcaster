package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonParser;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.models.session.JoinSessionRequest;
import com.rtm516.mcxboxbroadcast.core.nethernet.HttpRelaySignaling;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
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

import javax.net.ssl.SSLSession;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
import java.util.concurrent.Delayed;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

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

    private static final class TestSession extends SessionManagerCore {
        final List<TestRta> rtas = new ArrayList<>();
        final List<TestRelay> relays = new ArrayList<>();
        final List<Object> writes = new ArrayList<>();
        final TestLogger log;
        final ScheduledThreadPoolExecutor worker;
        int publications;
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
        boolean open = true;
        boolean retired;

        TestRta(TestSession session, String id) {
            super(session, "fake-token");
            this.id = id;
        }

        @Override public String getConnectionId() { return id; }
        @Override public boolean isOpen() { return open; }
        @Override void retire() { open = false; retired = true; }
    }

    private static final class TestClock extends ScheduledThreadPoolExecutor {
        final PriorityQueue<TestTask> tasks = new PriorityQueue<>(Comparator.comparingLong((TestTask task) -> task.deadline)
            .thenComparingLong(task -> task.sequence));
        long now;
        long sequence;

        TestClock() { super(1); }

        @Override public void execute(Runnable runnable) { schedule(runnable, 0, TimeUnit.NANOSECONDS); }

        @Override
        public ScheduledFuture<?> schedule(Runnable runnable, long delay, TimeUnit unit) {
            var task = new TestTask(runnable, now + unit.toNanos(delay), sequence++);
            tasks.add(task);
            return task;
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

        private final class TestTask extends FutureTask<Void> implements ScheduledFuture<Void> {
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

    private static final class TestLogger implements Logger {
        final List<Throwable> errors = new ArrayList<>();
        @Override public void info(String message) { }
        @Override public void warn(String message) { }
        @Override public void error(String message) { }
        @Override public void error(String message, Throwable ex) { errors.add(ex); }
        @Override public void debug(String message) { }
        @Override public Logger prefixed(String prefixString) { return this; }
    }
}
