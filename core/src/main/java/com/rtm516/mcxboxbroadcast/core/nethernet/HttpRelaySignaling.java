package com.rtm516.mcxboxbroadcast.core.nethernet;

import com.rtm516.mcxboxbroadcast.core.Constants;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.ping.PingUtil;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.http.websocketx.WebSocketHandshakeException;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ScheduledFuture;
import org.cloudburstmc.netty.channel.nethernet.NetherNetConstants;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPClientSignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetXboxRpcSignaling;
import org.cloudburstmc.netty.util.nethernet.IdentityUtils;
import org.jose4j.jwt.JwtClaims;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Relays offers from Xbox signaling to the target server's HTTP signaling and sends back its answer
 *
 * @see <a href="https://mojang.github.io/bedrock-protocol-docs/guides/nether-net-onboarding-guide/">NetherNet Onboarding Guide</a>
 */
public class HttpRelaySignaling extends NetherNetXboxRpcSignaling {
    // Cloudburst sends a signaling heartbeat every 50 seconds. Allow two missed replies.
    private static final int READ_IDLE_SECONDS = 120;
    /**
     * How long to wait after the last candidate before relaying the offer
     */
    private static final long GATHER_QUIET_MS = 500;

    /**
     * The longest to wait for candidates before relaying the offer
     */
    private static final long GATHER_MAX_MS = 3000;

    // Cloudburst allows 10 seconds per HTTP request, with a possible scheme fallback on the probe.
    private static final long RELAY_TIMEOUT_SECONDS = 35;
    private static final Pattern HTTP_FAILURE_SUMMARY = Pattern.compile(
        "^HTTP [0-9]{3}(?: without an SDP answer)?|^could not reach the signaling endpoint: (?:connect timed out|no response within [0-9]+ s|TLS failed)");
    private static final Pattern PROBE_STATUS = Pattern.compile("answered HTTP [0-9]{3} to the probe");

    /**
     * Connect error codes, mapped from the client's disconnect handling
     * The client shows these as InitialConnection-XX
     *
     * @see <a href="https://mojang.github.io/bedrock-protocol-docs/latest/types/disconnect-fail-reason/">DisconnectFailReason</a>
     */
    private static final int ERROR_SERVER_NOT_FOUND = 1; // InitialConnection-81 (NetherNetSessionNotFound)
    private static final int ERROR_CONNECT_REQUEST = 6; // InitialConnection-84 (NetherNetConnectRequest)

    private final InetSocketAddress target;
    private final StorageManager.PlayerHistoryStorage playerHistory;
    private final boolean allowIpv6;
    private final Logger logger;
    private final BiConsumer<HttpRelaySignaling, Throwable> disconnectListener;
    private final EventLoop offerLoop = eventLoopGroup.next();
    // Close and outbound side effects share this lock. Offer state belongs to the signaling event loop.
    private final Object transportLock = new Object();
    private volatile boolean closed;

    private final Map<OfferKey, PendingOffer> pendingOffers = new HashMap<>();
    private final Set<NetherNetHTTPClientSignaling> activeRelays = new HashSet<>();
    private final Set<FutureTask<Void>> activityChecks = new HashSet<>();

    public HttpRelaySignaling(long localNetworkId, String xboxToken, InetSocketAddress target, StorageManager.PlayerHistoryStorage playerHistory, boolean allowIpv6, Logger logger) {
        this(localNetworkId, xboxToken, target, playerHistory, allowIpv6, logger, (relay, cause) -> {});
    }

    /**
     * @param localNetworkId The local Network ID to use
     * @param xboxToken The Minecraft Bedrock Session authorization header ('MCToken ***')
     * @param target The server to relay offers to
     * @param playerHistory The player history to record validated relay activity in
     * @param allowIpv6 Whether to relay IPv6 candidates to the target server
     * @param logger The logger to use
     * @param disconnectListener Notified once when the transport fails unexpectedly
     */
    public HttpRelaySignaling(long localNetworkId, String xboxToken, InetSocketAddress target, StorageManager.PlayerHistoryStorage playerHistory, boolean allowIpv6, Logger logger, BiConsumer<HttpRelaySignaling, Throwable> disconnectListener) {
        super(localNetworkId, xboxToken);
        this.target = target;
        this.playerHistory = playerHistory;
        this.allowIpv6 = allowIpv6;
        this.logger = logger;
        this.disconnectListener = disconnectListener;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.pipeline().addBefore(ctx.name(), null, new IdleStateHandler(READ_IDLE_SECONDS, 0, 0));
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof IdleStateEvent) {
            transportFailed(ctx, ReadTimeoutException.INSTANCE);
        } else {
            super.userEventTriggered(ctx, event);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (cause instanceof IOException || cause instanceof DecoderException || cause instanceof WebSocketHandshakeException || !ctx.channel().isActive()) {
            transportFailed(ctx, cause);
        } else if (!closed) {
            logger.error("NetherNet signaling error", cause);
        }
    }

    private void transportFailed(ChannelHandlerContext ctx, Throwable cause) {
        CompletableFuture<?> connecting = connectFuture;
        if (connecting != null) {
            connecting.completeExceptionally(cause);
        }
        // A handshake can fail before Cloudburst assigns its channel field.
        boolean needsContextClose = channel != ctx.channel();
        boolean firstClose = closeTransport();
        if (needsContextClose) {
            ctx.close();
        }
        if (firstClose) {
            disconnectListener.accept(this, cause);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        try {
            if (closeTransport()) {
                disconnectListener.accept(this, new ClosedChannelException());
            }
        } finally {
            // Also clears the dependency's keepalive, connect future and pending JSON-RPC requests.
            super.channelInactive(ctx);
        }
    }

    @Override
    public boolean isActive() {
        return !closed && super.isActive();
    }

    @Override
    protected void dispatchSignalToPipeline(String sender, String rawMsg) {
        onOpenEventLoop(() -> handleSignal(sender, rawMsg));
    }

    private void handleSignal(String sender, String rawMsg) {
        NetherNetConstants.Signal signal = NetherNetConstants.parseSignal(rawMsg);
        if (signal == null) {
            return;
        }

        OfferKey key = new OfferKey(sender, signal.connectionId());
        PendingOffer previous = pendingOffers.get(key);
        switch (signal.type()) {
            case NetherNetConstants.RTC_NEGOTIATION_CONNECT_REQUEST -> {
                if (previous != null) {
                    finishOffer(previous, null);
                }
                logger.debug("Received offer for " + key);
                pendingOffers.put(key, new PendingOffer(key, signal.payload()));
            }
            case NetherNetConstants.RTC_NEGOTIATION_CANDIDATE_ADD -> {
                if (previous == null || previous.http != null) {
                    logger.debug("Dropping candidate for " + key + " outside the candidate gathering window");
                } else {
                    previous.addCandidate(signal.payload());
                }
            }
            case NetherNetConstants.RTC_NEGOTIATION_CONNECT_ERROR -> {
                if (previous != null) {
                    finishOffer(previous, null);
                }
                String code = signal.payload().matches("[0-9]{1,3}") ? " " + signal.payload() : "";
                logger.debug("Client reported connect error" + code + " for " + key);
            }
            default -> logger.debug("Unhandled signal from " + sender + ": " + signal.type());
        }
    }

    /**
     * Relay a pending offer to the server
     *
     * @param offer The pending offer
     */
    private void flush(PendingOffer offer) {
        synchronized (transportLock) {
            if (closed || pendingOffers.get(offer.key) != offer || offer.http != null) {
                return;
            }
            offer.cancelGatherTimers();
            logger.debug("Relaying offer for " + offer.key + " with " + offer.candidates.size() + " trickled candidates to " + targetString());
            try {
                // The target tracks pending joins by HTTP network ID. Keep the Xbox ID for the reply.
                NetherNetHTTPClientSignaling http = newHttpRelay();
                offer.http = http;
                activeRelays.add(http);
                http.setSignalHandler(offer.key.connectionId(),
                    signal -> onOpenEventLoop(() -> finishOffer(offer, () -> sendAnswer(offer, signal))));
                http.setFailureHandler(reason -> onOpenEventLoop(() -> failOffer(offer, ERROR_CONNECT_REQUEST, summarizeHttpFailure(reason))));
                offer.deadline = offerLoop.schedule(() -> failOffer(offer,
                    offer.probe == null ? ERROR_CONNECT_REQUEST : ERROR_SERVER_NOT_FOUND, "HTTP signaling timed out"),
                    RELAY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                offer.probe = http.connect(target);
                offer.probe.whenComplete((iceServers, error) -> onOpenEventLoop(() -> onProbeComplete(offer, error)));
            } catch (RuntimeException e) {
                failOffer(offer, ERROR_SERVER_NOT_FOUND, describeProbeFailure(e));
            }
        }
    }

    NetherNetHTTPClientSignaling newHttpRelay() {
        return new NetherNetHTTPClientSignaling(Constants.HTTP_SIGNALING);
    }

    private void onProbeComplete(PendingOffer offer, Throwable error) {
        synchronized (transportLock) {
            if (closed || pendingOffers.get(offer.key) != offer) {
                return;
            }
            offer.probe = null;
            if (error != null) {
                failOffer(offer, ERROR_SERVER_NOT_FOUND, describeProbeFailure(error));
                return;
            }
            try {
                String sdp = offer.completeSdp();
                offer.http.sendDescription(offer.key.sender(), allowIpv6 ? sdp : withoutIpv6Candidates(sdp));
            } catch (RuntimeException e) {
                failOffer(offer, ERROR_CONNECT_REQUEST, "Unable to submit the SDP offer (" + e.getClass().getSimpleName() + ")");
            }
        }
    }

    private void onOpenEventLoop(Runnable task) {
        if (closed) {
            return;
        }
        if (offerLoop.inEventLoop()) {
            if (!closed) {
                task.run();
            }
        } else {
            try {
                offerLoop.execute(() -> {
                    if (!closed) {
                        task.run();
                    }
                });
            } catch (RejectedExecutionException e) {
                if (!closed) {
                    throw e;
                }
            }
        }
    }

    private void finishOffer(PendingOffer offer, Runnable completion) {
        if (!pendingOffers.remove(offer.key, offer)) {
            return;
        }
        closeRelay(offer);
        synchronized (transportLock) {
            if (!closed && completion != null) {
                completion.run();
            }
        }
    }

    private void closeRelay(PendingOffer offer) {
        offer.cancelGatherTimers();
        if (offer.deadline != null) {
            offer.deadline.cancel(false);
        }
        if (offer.http != null && activeRelays.remove(offer.http)) {
            offer.http.close();
        }
        if (offer.probe != null) {
            offer.probe.cancel(false);
        }
    }

    private static String summarizeHttpFailure(String reason) {
        // Cloudburst's failure string can include the server's response body.
        var summary = HTTP_FAILURE_SUMMARY.matcher(String.valueOf(reason));
        return summary.find() ? summary.group() : "HTTP signaling did not return an answer";
    }

    private String describeProbeFailure(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        var status = PROBE_STATUS.matcher(String.valueOf(error.getMessage()));
        return PingUtil.describeProbeFailure(target, status.find() ? new IOException("Server " + status.group()) : error);
    }

    private void failOffer(PendingOffer offer, int errorCode, String reason) {
        finishOffer(offer, () -> {
            String message = "Failed to relay offer for " + offer.key + " to " + targetString() + ": " + reason;
            if (errorCode == ERROR_SERVER_NOT_FOUND) {
                logger.warn(message);
            } else {
                logger.error(message);
            }
            sendRelayError(offer, errorCode);
        });
    }

    private void sendAnswer(PendingOffer offer, String signal) {
        logger.debug("Relaying answer from " + targetString() + " for " + offer.key);
        try {
            sendSignal(offer.key.sender(), signal);
        } catch (IllegalStateException e) {
            logger.error("Failed to send answer for " + offer.key, e);
            return;
        }
        synchronized (transportLock) {
            if (closed) {
                return;
            }
            Instant answeredAt = Instant.now();
            // Identity validation can fetch signing keys. Keep it off the signaling loop.
            FutureTask<Void> check = new FutureTask<>(() -> {
                recordRelayedActivity(offer, answeredAt);
                return null;
            }) {
                @Override
                protected void done() {
                    synchronized (transportLock) {
                        activityChecks.remove(this);
                    }
                }
            };
            activityChecks.add(check);
            CompletableFuture.runAsync(check);
        }
    }

    /**
     * Remove IPv6 ICE candidates from an SDP so the client only connects to the target server over IPv4
     *
     * @param sdp The SDP to filter
     * @return The SDP without any IPv6 candidate lines
     */
    private static String withoutIpv6Candidates(String sdp) {
        StringBuilder out = new StringBuilder();
        for (String line : sdp.split("\r\n")) {
            String[] fields = line.trim().split(" ");
            if (line.startsWith("a=candidate:") && fields.length > 4 && NetUtil.isValidIpV6Address(fields[4])) {
                continue;
            }
            out.append(line).append("\r\n");
        }
        return out.toString();
    }

    private void sendRelayError(PendingOffer offer, int errorCode) {
        try {
            sendSignal(offer.key.sender(), NetherNetConstants.RTC_NEGOTIATION_CONNECT_ERROR + " " + offer.key.connectionId() + " " + errorCode);
        } catch (IllegalStateException e) {
            logger.debug("Failed to send connect error for " + offer.key + ": " + e.getMessage());
        }
    }

    /**
     * Record a relayed answer for a validated offer identity.
     *
     * @param offer The offer that was relayed
     */
    private void recordRelayedActivity(PendingOffer offer, Instant answeredAt) {
        if (closed) {
            return;
        }
        try {
            // Validates the token and that it belongs to this offer
            JwtClaims claims = IdentityUtils.validateSdp(offer.sdp);
            String xuid = claims.getStringClaimValue("xid");
            String gamertag = claims.getStringClaimValue("xname");
            if (xuid == null || !xuid.matches("[1-9][0-9]{0,19}")) {
                return;
            }
            Long.parseUnsignedLong(xuid);

            synchronized (transportLock) {
                if (!closed) {
                    playerHistory.lastSeen(xuid, answeredAt);
                    logger.info("Relayed bedrock client " + gamertag + " (" + xuid + ") to target server.");
                }
            }
        } catch (Exception e) {
            logger.debug("Unable to record last seen for " + offer.key + ": " + e.getClass().getSimpleName());
        }
    }

    @Override
    public void close() {
        closeTransport();
    }

    public Future<?> terminationFuture() {
        return eventLoopGroup.terminationFuture();
    }

    private boolean closeTransport() {
        synchronized (transportLock) {
            if (closed) {
                return false;
            }
            closed = true;
            for (FutureTask<Void> check : List.copyOf(activityChecks)) {
                check.cancel(true);
            }
        }
        if (offerLoop.inEventLoop()) {
            closeOnEventLoop();
        } else {
            offerLoop.execute(this::closeOnEventLoop);
        }
        return true;
    }

    private void closeOnEventLoop() {
        try {
            cancelOffers();
        } finally {
            // Choose a zero quiet period before Cloudburst requests its default graceful shutdown.
            // The event loop completes this task and queued channel cleanup before terminating.
            eventLoopGroup.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            super.close();
        }
    }

    private void cancelOffers() {
        // An idle Geyser extension can stop before its loader has resolved the offer or HTTP classes.
        if (!pendingOffers.isEmpty()) {
            for (PendingOffer offer : pendingOffers.values()) {
                closeRelay(offer);
            }
            pendingOffers.clear();
        }
    }

    private String targetString() {
        return PingUtil.endpointAddress(target);
    }

    private record OfferKey(String sender, String connectionId) {}

    private class PendingOffer {
        private final OfferKey key;
        private final String sdp;
        private final List<String> candidates = new ArrayList<>();

        private final ScheduledFuture<?> maxTimer;
        private ScheduledFuture<?> quietTimer;
        private ScheduledFuture<?> deadline;
        private NetherNetHTTPClientSignaling http;
        private CompletableFuture<?> probe;

        private PendingOffer(OfferKey key, String sdp) {
            this.key = key;
            this.sdp = sdp;

            this.maxTimer = offerLoop.schedule(() -> flush(this), GATHER_MAX_MS, TimeUnit.MILLISECONDS);
            restartQuietTimer();
        }

        private void addCandidate(String candidate) {
            candidates.add(candidate);
            restartQuietTimer();
        }

        private void restartQuietTimer() {
            if (quietTimer != null) {
                quietTimer.cancel(false);
            }
            quietTimer = offerLoop.schedule(() -> flush(this), GATHER_QUIET_MS, TimeUnit.MILLISECONDS);
        }

        private void cancelGatherTimers() {
            maxTimer.cancel(false);
            ScheduledFuture<?> timer = quietTimer;
            if (timer != null) {
                timer.cancel(false);
            }
        }

        /**
         * Add the trickled candidates to the offer, as HTTP signaling needs them all up front
         *
         * @return The offer with all of its candidates
         */
        private String completeSdp() {
            StringBuilder out = new StringBuilder(sdp.stripTrailing()).append("\r\n");
            for (String candidate : candidates) {
                candidate = candidate.trim();
                if (!candidate.isEmpty()) {
                    out.append(candidate.startsWith("a=") ? candidate : "a=" + candidate).append("\r\n");
                }
            }
            return out.toString();
        }
    }
}
