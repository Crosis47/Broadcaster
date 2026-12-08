package com.rtm516.mcxboxbroadcast.core;

import com.github.mizosoft.methanol.Methanol;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.models.session.Connection;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateHandleRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.JoinSessionRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionRef;
import com.rtm516.mcxboxbroadcast.core.models.privacy.PrivacySettingsResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.SocialSummaryResponse;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import com.rtm516.mcxboxbroadcast.core.nethernet.HttpRelaySignaling;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.concurrent.Future;
import net.lenni0451.commons.httpclient.exceptions.HttpRequestException;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.bedrock.model.MinecraftSession;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Simple manager to authenticate and create sessions on Xbox
 */
public abstract class SessionManagerCore {
    private static final Duration RTA_RENEWAL_INTERVAL = Duration.ofMinutes(90);
    private static final Duration RTA_RENEWAL_RETRY = Duration.ofMinutes(1);
    private static final Duration STABLE_CONNECTION = Duration.ofMinutes(1);
    private static final Duration SESSION_WRITE_RETRY = Duration.ofSeconds(2);
    private static final long SIGNALING_SHUTDOWN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(8);
    private static final int DEFAULT_PRESENCE_HEARTBEAT = 300;
    private static final long MAX_RECOVERY_DELAY_MILLIS = 60_000;

    private final AuthManager authManager;
    private final FriendManager friendManager;
    protected final HttpClient httpClient;
    protected final Logger logger;
    protected final Logger coreLogger;
    private final StorageManager storageManager;
    private final NotificationManager notificationManager;
    private final GalleryManager galleryManager;

    private volatile RtaWebsocketClient rtaWebsocket;
    protected volatile ExpandedSessionInfo sessionInfo;
    private volatile String lastSessionResponse = "{}";

    protected volatile boolean initialized;

    /**
     * Whether IPv6 candidates are relayed to the target server, or stripped so players connect over IPv4
     */
    protected boolean allowIpv6 = false;

    private HttpRelaySignaling signaling;
    private final List<Future<?>> closingRelays = new ArrayList<>();
    // Lifecycle work and primary session writes share this object's monitor. Transport callbacks
    // enqueue work without taking it. Shutdown can cancel the worker before waiting for the monitor.
    private volatile ScheduledFuture<?> lifecycleTask;
    private ScheduledFuture<?> showcaseTask;
    private ScheduledFuture<?> membershipTask;
    private final Set<AccountJob> accountJobs = new HashSet<>();
    private final AtomicBoolean membershipNoticeQueued = new AtomicBoolean();
    private boolean membershipPending;
    private volatile boolean stopped;
    private long lifecycleGeneration;
    private long renewalDeadline;
    private long sessionApiDeadline;
    private boolean sessionApiLimited;
    private boolean recovering;
    private boolean fullRecoveryRequired;
    private boolean lastRecoveryTargeted;
    private boolean refreshShowcase;
    private int recoveryAttempts;
    private long healthySince;

    /**
     * Create an instance of SessionManager
     *
     * @param storageManager The storage manager to use for storing data
     * @param notificationManager The notification manager to use for sending messages
     * @param logger The logger to use for outputting messages
     */
    public SessionManagerCore(StorageManager storageManager, NotificationManager notificationManager, Logger logger) {
        this.httpClient = Methanol.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .requestTimeout(Duration.ofMillis(Integer.getInteger("http.request.timeout", 5000)))
            .build();

        this.logger = logger;
        this.coreLogger = logger.prefixed("");
        this.storageManager = storageManager;
        this.notificationManager = notificationManager;

        this.authManager = new AuthManager(notificationManager, storageManager, logger);

        this.friendManager = new FriendManager(httpClient, logger, this);
        this.galleryManager = new GalleryManager(logger, this);
    }

    /**
     * Get the Xbox LIVE friend manager for this session manager
     *
     * @return The friend manager
     */
    public FriendManager friendManager() {
        return friendManager;
    }

    /**
     * Get the notification manager for this session manager
     *
     * @return The notification manager
     */
    public NotificationManager notificationManager() {
        return notificationManager;
    }

    /**
     * Get the gallery manager for this session manager
     *
     * @return The gallery manager
     */
    public GalleryManager galleryManager() {
        return galleryManager;
    }

    /**
     * Get the scheduled thread pool for this session manager
     *
     * @return The scheduled thread pool
     */
    public abstract ScheduledExecutorService scheduledThread();

    /**
     * Get the session ID for this session manager
     *
     * @return The session ID
     */
    public abstract String getSessionId();

    /**
     * Get the logger for this session manager
     * @return The logger
     */
    public Logger logger() {
        return logger;
    }

    /**
     * Get the Bedrock Auth Manager for the current user.
     * Starts the auto auth process if not logged in.
     *
     * @return The authenticated BedrockAuthManager
     */
    protected BedrockAuthManager getAuthManager() {
        return authManager.getManager();
    }

    /**
     * Initialize the session manager with the given session information
     *
     * @throws SessionCreationException If the session failed to create either because it already exists or some other reason
     * @throws SessionUpdateException   If the session data couldn't be set due to some issue
     */
    public void init() throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();
        if (this.initialized) {
            throw new SessionCreationException("Already initialized!");
        }

        logger.info("Starting SessionManager...");

        try {
            getAuthManager();
        } catch (AuthenticationException e) {
            checkAuthFailure(e, "Xbox sign-in");
            throw e;
        }
        ensureRunning();

        logger.info("Successfully authenticated as " + getGamertag() + " (" + getXuid() + "). Friends: " + friendCount());

        if (sessionInfo != null) {
            if (sessionInfo.getHostName().isEmpty()) {
                sessionInfo.setHostName(getGamertag());
            }
            if (sessionInfo.getWorldName().isEmpty()) {
                sessionInfo.setWorldName(sessionInfo.getHostName());
            }
        }

        checkPrivacySettings();
        ensureRunning();

        if (handleFriendship()) {
            logger.info("Waiting for friendship to be processed...");
            try {
                Thread.sleep(5000); // TODO Do a real callback not just wait
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SessionCreationException("Interrupted while waiting for Xbox friendships", e);
            }
        }

        logger.info("Creating Xbox LIVE session...");

        synchronized (this) {
            ensureRunning();
            if (initialized) {
                throw new SessionCreationException("Already initialized!");
            }

            try {
                createSession(true);
                updatePresence();
                ensureRunning();
            } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
                closeRtaWebsocket();
                shutdownNetherNet();
                throw e;
            }

            logger.info("Creation of Xbox LIVE session was successful!");
            startLifecycle();
            authManager.setOnDeviceTokenRefreshCallback(() -> scheduleAccountJob(this::refreshSession, Duration.ZERO));
        }
    }

    synchronized void startLifecycle() {
        if (stopped) {
            return;
        }
        initialized = true;
        if (sessionInfo != null) {
            resetRenewalDeadline();
            healthySince = nanoTime();
            if (connectionsHealthy()) {
                scheduleLifecycle(RTA_RENEWAL_INTERVAL);
                scheduleMembershipUpdate(sessionApiCooldown());
            } else {
                requestRecovery(false, null);
            }
        }
    }

    /**
     * Handle the friendship of the current user to the main session if needed
     *
     * @return True if the friendship is being handled, false otherwise
     */
    protected abstract boolean handleFriendship() throws SessionCreationException;

    /**
     * Setup a new session and its prerequisites
     *
     * @throws SessionCreationException If the initial creation of the session fails
     * @throws SessionUpdateException If the updating of the session information fails
     */
    void createSession(boolean initializeShowcase) throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();
        try {
            createSessionInternal(initializeShowcase);
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            closeRtaWebsocket();
            shutdownNetherNet();
            throw e;
        }
    }

    private void createSessionInternal(boolean initializeShowcase) throws SessionCreationException, SessionUpdateException {
        // We only need a websocket for the primary session manager
        if (this.sessionInfo != null) {
            // Update the current session XUID
            this.sessionInfo.setXuid(getXuid());

            closeRtaWebsocket();
            shutdownNetherNet();
            rtaWebsocket = connectRtaWebsocket();
            this.sessionInfo.setConnectionId(rtaWebsocket.getConnectionId());

            connectNetherNet(false);
        }

        ensureRunning();
        publishSession();
        if (sessionInfo != null && !connectionsHealthy()) {
            throw new SessionCreationException("A session WebSocket closed during publication", new ClosedChannelException());
        }

        ensureRunning();
        onSessionCreated();
        if (initializeShowcase && storageManager != null) {
            scheduleShowcase();
        }
    }

    final synchronized void scheduleShowcase() {
        if (stopped || (showcaseTask != null && !showcaseTask.isDone())) {
            return;
        }
        showcaseTask = scheduleAccountJob(() -> {
            try {
                File screenshot = storageManager.screenshot();
                if (screenshot.isFile() && galleryManager().setShowcase(screenshot)) {
                    logger.info("Showcase image confirmed by the gallery");
                }
            } catch (RuntimeException e) {
                logger.warn("Could not sync the optional showcase image");
            }
        }, Duration.ZERO);
    }

    /**
     * Called after session publication or after a replacement RTA connection ID has been written
     */
    protected void onSessionCreated() {
    }

    /**
     * Push the session to the session directory and create an activity handle for it
     * This is safe to call again without recreating the websocket or NetherNet connections
     *
     * @throws SessionCreationException If the creation of the session handle fails
     * @throws SessionUpdateException If the updating of the session information fails
     */
    protected void publishSession() throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();
        writeSession();
        String sessionId = getSessionId();
        String handleId = createActivityHandle(sessionId);
        if (sessionInfo != null) {
            sessionInfo.publishReference(sessionId, handleId);
        }
    }

    final String lastSessionResponse() {
        return lastSessionResponse;
    }

    final String createActivityHandle(String sessionId) throws SessionCreationException, SessionUpdateException {
        CreateHandleRequest createHandleContent = new CreateHandleRequest(
            1,
            "activity",
            new SessionRef(
                Constants.SERVICE_CONFIG_ID,
                Constants.TEMPLATE_NAME,
                sessionId
            )
        );

        // Make the request to create the session handle
        ensureSessionApiReady();
        HttpRequest createHandleRequest;
        try {
            createHandleRequest = HttpRequest.newBuilder()
                .uri(Constants.CREATE_HANDLE)
                .header("Content-Type", "application/json")
                .header("Authorization", sessionAuthorization())
                .header("x-xbl-contract-version", "107")
                .POST(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(createHandleContent)))
                .build();
        } catch (JsonParseException e) {
            throw new SessionCreationException("Unable to encode the Xbox activity handle request");
        }

        // Read the handle response
        HttpResponse<String> createHandleResponse;
        try {
            createHandleResponse = sendXboxRequest(createHandleRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionCreationException("Interrupted while creating the Xbox activity handle", e);
        } catch (IOException e) {
            throw new SessionCreationException("Unable to create the Xbox activity handle", e);
        }

        int status = createHandleResponse.statusCode();
        lastSessionResponse = Constants.GSON.toJson(Map.of("status", status, "handleConfirmed", false));
        checkSessionApiRateLimit(createHandleResponse, "Xbox activity handle creation");
        if (status != 200 && status != 201) {
            throw new SessionCreationException("Unable to create Xbox activity handle, got status " + status,
                new XboxResponse.StatusException(status));
        }

        String id;
        try {
            JsonObject body = XboxResponse.JSON.fromJson(createHandleResponse.body(), JsonObject.class);
            id = body == null ? null : XboxResponse.string(body.get("id"));
        } catch (JsonParseException e) {
            throw new SessionCreationException("Invalid Xbox activity handle response");
        }
        if (id == null || !id.matches("[A-Za-z0-9_-]+")) {
            throw new SessionCreationException("Xbox activity response did not contain a usable handle ID");
        }
        lastSessionResponse = Constants.GSON.toJson(Map.of("status", status, "handleConfirmed", true));
        return id;
    }

    <T> HttpResponse<T> sendXboxRequest(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return httpClient.send(request, handler);
    }

    /**
     * Update the session information using the stored information
     *
     * @throws SessionUpdateException If the update fails
     */
    protected abstract void writeSession() throws SessionUpdateException;

    /**
     * Update the nonces in the session based on the current players
     *
     * @throws SessionUpdateException If the update fails
     */
    public void updateNonces() throws SessionUpdateException {
        // Nothing by default
    }

    /**
     * The internal method for making the web request to update the session
     *
     * @param url The url to send the PUT request containing the session data
     * @param data The data to update the session with
     * @return The response body from the request
     * @throws SessionUpdateException If the update fails
     */
    protected String updateSessionInternal(String url, Object data) throws SessionUpdateException {
        HttpResponse<String> response = putSession(url, data);
        int status = response.statusCode();
        if (status != 200 && status != 201) {
            throw new SessionUpdateException("Unable to update Xbox session, got status " + status,
                new XboxResponse.StatusException(status));
        }
        return response.body();
    }

    final HttpResponse<String> putSession(String url, Object data) throws SessionUpdateException {
        ensureSessionApiReady();
        HttpRequest createSessionRequest;
        try {
            createSessionRequest = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", sessionAuthorization())
                .header("x-xbl-contract-version", "107")
                .PUT(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(data)))
                .build();
        } catch (JsonParseException e) {
            throw new SessionUpdateException("Unable to encode Xbox session information");
        }

        HttpResponse<String> createSessionResponse;
        try {
            createSessionResponse = sendXboxRequest(createSessionRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionUpdateException("Interrupted while writing the Xbox session", e);
        } catch (IOException e) {
            throw new SessionUpdateException("Unable to write the Xbox session", e);
        }

        checkSessionApiRateLimit(createSessionResponse, "Xbox session write");
        return createSessionResponse;
    }

    /** Fallback watchdog, called at the existing session update interval. */
    protected synchronized boolean checkConnection() {
        if (!initialized || stopped || recovering) {
            return false;
        }
        if (!connectionsHealthy()) {
            requestRecovery(false, null);
            return false;
        }
        return sessionApiCooldown().isZero();
    }

    void onRtaClosed(RtaWebsocketClient websocket, int code, String reason) {
        executeSessionTask(() -> {
            synchronized (this) {
                if (initialized && !stopped && websocket == rtaWebsocket) {
                    logger.debug("Recovering after RTA close " + code);
                    requestRecovery(false, null);
                }
            }
        });
    }

    void onNetherNetClosed(HttpRelaySignaling connection, Throwable cause) {
        executeSessionTask(() -> {
            synchronized (this) {
                if (initialized && !stopped && connection == signaling) {
                    requestRecovery(false, cause);
                }
            }
        });
    }

    void onRtaSessionChanged(RtaWebsocketClient websocket) {
        if (websocket != rtaWebsocket || stopped || !membershipNoticeQueued.compareAndSet(false, true)) {
            return;
        }
        executeSessionTask(() -> {
            synchronized (this) {
                membershipNoticeQueued.set(false);
                requestMembershipUpdate();
            }
        });
    }

    void onRtaFriendChanged(RtaWebsocketClient websocket) {
        if (websocket == rtaWebsocket && !stopped) {
            friendManager().acceptPendingFriendRequests();
        }
    }

    final synchronized void requestMembershipUpdate() {
        membershipPending = true;
        scheduleMembershipUpdate(sessionApiCooldown());
    }

    private void scheduleMembershipUpdate(Duration delay) {
        if (membershipPending && initialized && !recovering && membershipTask == null) {
            membershipTask = scheduleSessionTask(this::reconcileMembership, delay);
        }
    }

    private synchronized void reconcileMembership() {
        membershipTask = null;
        if (stopped || !membershipPending || recovering) {
            return;
        }
        if (!checkConnection()) {
            scheduleMembershipUpdate(sessionApiCooldown());
            return;
        }
        try {
            updateNonces();
            membershipPending = false;
        } catch (SessionUpdateException e) {
            Duration delay = sessionRetryDelay(e);
            logLifecycleFailure("Session membership refresh failed, retrying in " + retrySeconds(delay) + " seconds", e);
            scheduleMembershipUpdate(delay);
        }
    }

    final ScheduledFuture<?> scheduleSessionTask(Runnable task, Duration delay) {
        if (!stopped) {
            try {
                return scheduledThread().schedule(task, delayNanos(delay), TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException ignored) {
                // The session's executor has been shut down.
            }
        }
        return null;
    }

    final ScheduledFuture<?> scheduleAccountJob(Runnable task, Duration delay) {
        return scheduleAccountJob(task, delayNanos(delay), 0);
    }

    final void cancelPendingAccountJob(ScheduledFuture<?> future) {
        synchronized (accountJobs) {
            future.cancel(false);
            accountJobs.removeIf(job -> job.future == future);
        }
    }

    final void scheduleAccountPoll(Runnable task, long initialSeconds, long intervalSeconds) {
        scheduleAccountJob(task, TimeUnit.SECONDS.toNanos(initialSeconds), TimeUnit.SECONDS.toNanos(intervalSeconds));
    }

    private ScheduledFuture<?> scheduleAccountJob(Runnable task, long delay, long interval) {
        synchronized (accountJobs) {
            if (stopped) {
                return null;
            }
            AccountJob job = new AccountJob(task, interval > 0);
            try {
                job.future = job.periodic
                    ? scheduledThread().scheduleWithFixedDelay(job, delay, interval, TimeUnit.NANOSECONDS)
                    : scheduledThread().schedule(job, delay, TimeUnit.NANOSECONDS);
                accountJobs.add(job);
                return job.future;
            } catch (RejectedExecutionException ignored) {
                return null;
            }
        }
    }

    private final class AccountJob implements Runnable {
        private final Runnable task;
        private final boolean periodic;
        private ScheduledFuture<?> future;

        private AccountJob(Runnable task, boolean periodic) {
            this.task = task;
            this.periodic = periodic;
        }

        @Override
        public void run() {
            try {
                if (!stopped) {
                    task.run();
                }
            } finally {
                if (!periodic) {
                    synchronized (accountJobs) {
                        accountJobs.remove(this);
                    }
                }
            }
        }
    }

    private void executeSessionTask(Runnable task) {
        if (stopped) {
            return;
        }
        try {
            scheduledThread().execute(task);
        } catch (RejectedExecutionException ignored) {
            // The session's executor has been shut down.
        }
    }

    protected synchronized void refreshSession() {
        if (!initialized || stopped) {
            return;
        }
        if (sessionInfo != null) {
            refreshShowcase = true;
            requestRecovery(true, null);
            return;
        }

        try {
            createSession(true);
            logger.debug("Session recreated after device token refresh");
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            logger.error("Failed to recreate session after device token refresh", e);
        }
    }

    private boolean rtaHealthy() {
        return rtaWebsocket != null && rtaWebsocket.isOpen();
    }

    private boolean connectionsHealthy() {
        return rtaHealthy() && signaling != null && signaling.isActive();
    }

    private void requestRecovery(boolean full, Throwable cause) {
        fullRecoveryRequired |= full;
        if (recovering) {
            return;
        }
        if (nanoTime() - healthySince >= STABLE_CONNECTION.toNanos()) {
            recoveryAttempts = 0;
            lastRecoveryTargeted = false;
        } else if (lastRecoveryTargeted) {
            // A replacement that fails again before it settles needs a fresh publication.
            fullRecoveryRequired = true;
        }
        recovering = true;
        if (!full) {
            if (!rtaHealthy()) {
                logger.warn("RTA WebSocket disconnected, recreating broadcast session");
            } else if (fullRecoveryRequired) {
                logger.warn("Replacement NetherNet signaling disconnected, recreating broadcast session");
            } else {
                logger.warn("NetherNet signaling disconnected (RTA healthy), reconnecting");
            }
            logDisconnectCause(cause);
        }
        scheduleLifecycle(recoveryAttempts == 0 ? Duration.ZERO : recoveryDelay());
    }

    private Duration recoveryDelay() {
        return recoveryDelay(recoveryAttempts);
    }

    static Duration recoveryDelay(int attempts) {
        long base = Math.min(1_000L << Math.min(attempts, 6), MAX_RECOVERY_DELAY_MILLIS);
        long minimum = base == MAX_RECOVERY_DELAY_MILLIS ? base * 3 / 4 : base;
        long maximum = Math.min(base + base / 4, MAX_RECOVERY_DELAY_MILLIS);
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(minimum, maximum + 1));
    }

    long nanoTime() {
        return System.nanoTime();
    }

    private void resetRenewalDeadline() {
        renewalDeadline = nanoTime() + RTA_RENEWAL_INTERVAL.toNanos();
    }

    private void scheduleLifecycle(Duration delay) {
        if (stopped) {
            return;
        }
        if (lifecycleTask != null) {
            lifecycleTask.cancel(false);
        }
        try {
            long generation = ++lifecycleGeneration;
            lifecycleTask = scheduledThread().schedule(() -> runLifecycle(generation), delayNanos(delay), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException ignored) {
            lifecycleTask = null;
            recovering = false;
        }
    }

    private synchronized void runLifecycle(long generation) {
        if (generation != lifecycleGeneration || stopped || !initialized) {
            return;
        }

        if (!recovering && !connectionsHealthy()) {
            requestRecovery(false, null);
            return;
        }
        if (recovering) {
            recoverSession();
        } else {
            try {
                renewRtaWebsocket();
                resetRenewalDeadline();
            } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
                if (!stopped) {
                    Duration delay = longerDelay(RTA_RENEWAL_RETRY, sessionApiCooldown());
                    renewalDeadline = nanoTime() + delayNanos(delay);
                    logLifecycleFailure("RTA renewal failed, retrying in " + retrySeconds(delay) + " seconds", e);
                }
            }
        }

        if (!stopped && !recovering) {
            if (!connectionsHealthy()) {
                requestRecovery(false, null);
            } else {
                scheduleLifecycle(Duration.ofNanos(Math.max(0, renewalDeadline - nanoTime())));
            }
        }
    }

    private void recoverSession() {
        long started = nanoTime();
        recoveryAttempts = Math.min(recoveryAttempts + 1, Integer.MAX_VALUE - 1);
        try {
            if (!fullRecoveryRequired && rtaHealthy()) {
                try {
                    connectNetherNet(true);
                    if (!connectionsHealthy()) {
                        throw new SessionCreationException("A session WebSocket closed during signaling recovery");
                    }
                    connectionRestored(true);
                    logger.info("NetherNet signaling reconnected in " + elapsedSeconds(started) + " seconds");
                    return;
                } catch (SessionRateLimitException e) {
                    throw e;
                } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
                    if (stopped || Thread.currentThread().isInterrupted()) {
                        throw e;
                    }
                    logLifecycleFailure("NetherNet signaling recovery unsuccessful, recreating broadcast session", e);
                }
            }
            fullRecoveryRequired = true;
            createSession(refreshShowcase);
            resetRenewalDeadline();
            connectionRestored(false);
            logger.info("Broadcast session restored in " + elapsedSeconds(started) + " seconds");
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            if (stopped) {
                recovering = false;
                return;
            }
            Duration delay = longerDelay(recoveryDelay(), sessionApiCooldown());
            if (e instanceof SessionRateLimitException limited) {
                delay = longerDelay(delay, limited.retryAfter());
            }
            logLifecycleFailure("Session recovery failed, retrying in " + retrySeconds(delay) + " seconds (attempt " + (recoveryAttempts + 1) + ")", e);
            scheduleLifecycle(delay);
        }
    }

    private void connectionRestored(boolean targeted) {
        healthySince = nanoTime();
        lastRecoveryTargeted = targeted;
        recovering = false;
        fullRecoveryRequired = false;
        refreshShowcase = false;
        membershipPending |= !targeted;
        scheduleMembershipUpdate(sessionApiCooldown());
    }

    final Duration sessionRetryDelay(Exception e) {
        Duration delay = sessionRetryDelay();
        return e instanceof SessionRateLimitException limit ? longerDelay(delay, limit.retryAfter()) : delay;
    }

    final Duration sessionRetryDelay() {
        return longerDelay(SESSION_WRITE_RETRY, sessionApiCooldown());
    }

    private static Duration longerDelay(Duration first, Duration second) {
        return first.compareTo(second) >= 0 ? first : second;
    }

    static long retrySeconds(Duration delay) {
        return delay.toSeconds() + (delay.getNano() > 0 ? 1 : 0);
    }

    static long delayNanos(Duration delay) {
        // Keep deadlines within the range where subtraction remains safe even if nanoTime wraps.
        Duration maximum = Duration.ofNanos(Long.MAX_VALUE / 2);
        return delay.compareTo(maximum) > 0 ? maximum.toNanos() : delay.toNanos();
    }

    private void logDisconnectCause(Throwable cause) {
        if (cause == null || cause instanceof ClosedChannelException) {
            return;
        }
        if (cause instanceof IOException || cause instanceof ReadTimeoutException) {
            logger.debug("NetherNet signaling disconnected (" + cause.getClass().getSimpleName() + ")");
        } else {
            logger.error("NetherNet signaling transport failed (" + cause.getClass().getSimpleName() + ")");
        }
    }

    private String elapsedSeconds(long started) {
        return String.format(Locale.ROOT, "%.1f", (nanoTime() - started) / 1_000_000_000.0);
    }

    private void logLifecycleFailure(String message, Exception failure) {
        if (failure instanceof RuntimeException) {
            logger.error(message + " (" + failure.getClass().getSimpleName() + ")");
        } else {
            logger.warn(message + " (" + failure.getMessage() + ")");
            if (failure.getCause() != null) {
                logger.debug("Underlying failure: " + failure.getCause().getClass().getSimpleName());
            }
        }
    }

    void renewRtaWebsocket() throws SessionCreationException, SessionUpdateException {
        RtaWebsocketClient previous = rtaWebsocket;
        RtaWebsocketClient replacement = connectRtaWebsocket();
        try {
            if (!replacement.isOpen()) {
                throw new SessionCreationException("Replacement RTA WebSocket closed before publication");
            }
            updateSessionInternal(Constants.CREATE_SESSION.formatted(getSessionId()), new JoinSessionRequest(sessionInfo, replacement.getConnectionId()));
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            replacement.retire();
            throw e;
        }

        sessionInfo.setConnectionId(replacement.getConnectionId());
        sessionInfo.publishReference(sessionInfo.getSessionId(), sessionInfo.getHandleId());
        rtaWebsocket = replacement;
        logger.debug("Renewed the RTA WebSocket");
        try {
            ensureRunning();
            onSessionCreated();
            requestMembershipUpdate();
        } finally {
            previous.retire();
        }
    }

    /**
     * Use the data in the cache to get the Xbox authentication header
     *
     * @return The formatted XBL3.0 authentication header
     */
    public String getTokenHeader() {
        return xboxAuthorization();
    }

    private String xboxAuthorization() {
        return authManager.credential(credentialManager(),
                manager -> manager.getXboxLiveXstsToken().getUpToDate().getAuthorizationHeader());
    }

    private BedrockAuthManager credentialManager() {
        BedrockAuthManager cached = authManager.getCachedManager();
        return cached != null ? cached : getAuthManager();
    }

    final String sessionAuthorization() throws SessionUpdateException {
        String authorization;
        try {
            authorization = getTokenHeader();
        } catch (Exception e) {
            checkAuthFailure(e, "Xbox session authentication");
            throw new SessionUpdateException("Unable to get Xbox session authorization", e);
        }
        ensureRunning();
        return authorization;
    }

    private void checkAuthFailure(Exception error, String operation) throws SessionRateLimitException {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            } else if (cause instanceof HttpRequestException request) {
                var response = request.getResponse();
                String retryAfter = response.getFirstHeader("Retry-After").orElse(null);
                if (isRateLimited(response.getStatusCode(), retryAfter)) {
                    SessionRateLimitException limited = new SessionRateLimitException(operation, retryAfter);
                    recordSessionApiLimit(limited);
                    throw limited;
                }
            }
        }
    }

    final void checkSessionApiRateLimit(HttpResponse<?> response, String operation) throws SessionRateLimitException {
        String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
        if (isRateLimited(response.statusCode(), retryAfter)) {
            SessionRateLimitException limited = new SessionRateLimitException(operation, retryAfter);
            recordSessionApiLimit(limited);
            throw limited;
        }
    }

    private static boolean isRateLimited(int status, String retryAfter) {
        return status == 429 || (status == 503 && retryAfter != null && !retryAfter.isBlank());
    }

    private synchronized Duration sessionApiCooldown() {
        if (!sessionApiLimited) {
            return Duration.ZERO;
        }
        long remaining = sessionApiDeadline - nanoTime();
        if (remaining <= 0) {
            sessionApiLimited = false;
            return Duration.ZERO;
        }
        return Duration.ofNanos(remaining);
    }

    private synchronized void recordSessionApiLimit(SessionRateLimitException limit) {
        Duration delay = longerDelay(SESSION_WRITE_RETRY, limit.retryAfter());
        if (delay.compareTo(sessionApiCooldown()) > 0) {
            sessionApiDeadline = nanoTime() + delayNanos(delay);
            sessionApiLimited = true;
        }
    }

    final void ensureSessionApiReady() throws SessionUpdateException {
        ensureRunning();
        Duration cooldown = sessionApiCooldown();
        if (!cooldown.isZero()) {
            throw new SessionRateLimitException("Xbox session API", cooldown);
        }
    }

    private void ensureRunning() throws SessionUpdateException {
        if (stopped || Thread.currentThread().isInterrupted()) {
            throw new SessionUpdateException("Session lifecycle was cancelled");
        }
    }

    final boolean isStopped() {
        return stopped;
    }

    final boolean isInitialized() {
        return initialized && !stopped;
    }

    /**
     * Open and subscribe a new RTA WebSocket before using its connection ID in a session write.
     */
    RtaWebsocketClient connectRtaWebsocket() throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();
        RtaWebsocketClient websocket = new RtaWebsocketClient(this, sessionAuthorization());
        try {
            websocket.connect();
            websocket.getConnectionIdFuture().get(Constants.WEBSOCKET_CONNECTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            websocket.retire();
            throw new SessionCreationException("Interrupted while connecting the RTA WebSocket", e);
        } catch (TimeoutException e) {
            websocket.retire();
            throw new SessionCreationException("Timed out waiting for an RTA connection ID", e);
        } catch (ExecutionException e) {
            websocket.retire();
            if (e.getCause() instanceof SessionRateLimitException limited) {
                recordSessionApiLimit(limited);
                throw limited;
            }
            throw new SessionCreationException("Unable to connect the RTA WebSocket", e.getCause());
        } catch (RuntimeException e) {
            websocket.retire();
            throw e;
        }
        if (!websocket.isOpen()) {
            websocket.retire();
            throw new SessionCreationException("RTA WebSocket closed after receiving its connection ID", new ClosedChannelException());
        }
        return websocket;
    }

    private void closeRtaWebsocket() {
        RtaWebsocketClient websocket = rtaWebsocket;
        rtaWebsocket = null;
        if (websocket != null) {
            websocket.retire();
        }
    }

    private void connectNetherNet(boolean repair) throws SessionCreationException, SessionUpdateException {
        ensureRunning();
        shutdownNetherNet();

        MinecraftSession minecraftSession;
        try {
            minecraftSession = signalingCredentials();
        } catch (SessionRateLimitException e) {
            throw e;
        } catch (Exception e) {
            checkAuthFailure(e, "Minecraft signaling authentication");
            throw new SessionCreationException("Unable to get Minecraft signaling authorization", e);
        }
        long netherNetId = sessionInfo.getNetherNetId().longValue();
        String pmsgId = minecraftSession.getParsedToken().getPayload().reqString("pmid");
        if (pmsgId.isBlank()) {
            throw new SessionCreationException("Minecraft signaling token did not contain a player messaging ID");
        }

        HttpRelaySignaling replacement = newRelay(netherNetId, minecraftSession.getAuthorizationHeader(), this::onNetherNetClosed);
        try {
            // The dependency completes connect only after its authenticated TURN RPC succeeds.
            replacement.connect(null).get(Constants.WEBSOCKET_CONNECTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            ensureRunning();
            if (repair && !rtaHealthy()) {
                throw new SessionCreationException("RTA WebSocket closed during signaling recovery");
            }
            if (repair && !Objects.equals(sessionInfo.getPmsgId(), pmsgId)) {
                Connection connection = new Connection(sessionInfo.getNetherNetId(), pmsgId);
                updateSessionInternal(Constants.CREATE_SESSION.formatted(getSessionId()),
                    Map.of("properties", Map.of("custom", Map.of("SupportedConnections", List.of(connection)))));
            }
            if (!replacement.isActive()) {
                throw new SessionCreationException("NetherNet signaling closed during setup", new ClosedChannelException());
            }
            sessionInfo.setPmsgId(pmsgId);
            signaling = replacement;
            if (!repair) {
                logger.info("NetherNet signaling started on ID: " + netherNetId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionCreationException("Interrupted while starting NetherNet signaling", e);
        } catch (TimeoutException e) {
            throw new SessionCreationException("Timed out waiting for NetherNet signaling readiness", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (cause instanceof WebSocketClientHandshakeException handshake && handshake.response() != null) {
                var response = handshake.response();
                String retryAfter = response.headers().get("Retry-After");
                if (isRateLimited(response.status().code(), retryAfter)) {
                    SessionRateLimitException limited = new SessionRateLimitException("NetherNet WebSocket upgrade", retryAfter);
                    recordSessionApiLimit(limited);
                    throw limited;
                }
            }
            throw new SessionCreationException("Unable to start NetherNet signaling", cause);
        } finally {
            if (signaling != replacement) {
                closeNetherNetRelay(replacement);
            }
        }
    }

    MinecraftSession signalingCredentials() throws IOException, SessionRateLimitException {
        Duration cooldown = sessionApiCooldown();
        if (!cooldown.isZero()) {
            BedrockAuthManager cached = authManager.getCachedManager();
            MinecraftSession token = cached == null ? null : cached.getMinecraftSession().getCached();
            if (token == null || token.isExpired()) {
                throw new SessionRateLimitException("Minecraft signaling authentication", cooldown);
            }
            return token;
        }
        return minecraftCredential();
    }

    private MinecraftSession minecraftCredential() {
        return authManager.credential(credentialManager(), manager -> manager.getMinecraftSession().getUpToDate());
    }

    /**
     * Creates a fresh, unconnected relay for initial setup or repair. A custom relay should
     * pass the supplied disconnect listener to its constructor so the coordinator can repair it.
     */
    protected HttpRelaySignaling newRelay(long netherNetId, String authorization,
                                         BiConsumer<HttpRelaySignaling, Throwable> disconnectListener) {
        return new HttpRelaySignaling(netherNetId, authorization,
            InetSocketAddress.createUnresolved(sessionInfo.getIp(), sessionInfo.getPort()), storageManager.playerHistory(),
            allowIpv6, logger, disconnectListener);
    }

    /**
     * Stop the current session and close the websocket
     */
    public void shutdown() {
        cancelAccountWork();
        ScheduledFuture<?> task = lifecycleTask;
        if (task != null) {
            task.cancel(true);
        }
        try {
            synchronized (this) {
                initialized = false;
                if (membershipTask != null) {
                    membershipTask.cancel(false);
                    membershipTask = null;
                }
                if (lifecycleTask != null) {
                    lifecycleTask.cancel(false);
                    lifecycleTask = null;
                }
                recovering = false;
                try {
                    closeRtaWebsocket();
                } finally {
                    shutdownNetherNet();
                }
            }
        } finally {
            awaitNetherNetShutdown();
        }
    }

    final void cancelAccountWork() {
        synchronized (accountJobs) {
            stopped = true;
            for (AccountJob job : accountJobs) {
                job.future.cancel(true);
            }
            accountJobs.clear();
        }
        friendManager().cancelRequester(this);
        authManager.close();
    }

    void onManualFriendRemoved(String xuid, Instant previousActivity) {
    }

    private void shutdownNetherNet() {
        if (signaling != null) {
            HttpRelaySignaling previous = signaling;
            signaling = null;
            closeNetherNetRelay(previous);
        }
    }

    private void closeNetherNetRelay(HttpRelaySignaling relay) {
        closingRelays.removeIf(Future::isDone);
        closingRelays.add(relay.terminationFuture());
        relay.close();
    }

    private void awaitNetherNetShutdown() {
        List<Future<?>> pending;
        synchronized (this) {
            pending = List.copyOf(closingRelays);
        }
        long deadline = System.nanoTime() + SIGNALING_SHUTDOWN_TIMEOUT_NANOS;
        for (Future<?> termination : pending) {
            if (!termination.awaitUninterruptibly(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                logger.warn("Timed out waiting for the NetherNet signaling event loop to stop");
                break;
            }
        }
        synchronized (this) {
            closingRelays.removeIf(Future::isDone);
        }
    }

    /**
     * Update the presence of the current user on Xbox LIVE
     */
    protected synchronized void updatePresence() {
        if (stopped) {
            return;
        }
        int heartbeatAfter = DEFAULT_PRESENCE_HEARTBEAT;
        boolean updated = false;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(Constants.USER_PRESENCE.formatted(getXuid())))
                .header("Content-Type", "application/json")
                .header("Authorization", getTokenHeader())
                .header("x-xbl-contract-version", "3")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\": \"active\"}"))
                .build();
            ensureRunning();
            HttpResponse<Void> response = sendXboxRequest(request, HttpResponse.BodyHandlers.discarding());

            if (response.statusCode() != 200) {
                logger.error("Failed to update presence, got status " + response.statusCode());
            } else {
                updated = true;
                long requestedDelay = response.headers().firstValueAsLong("X-Heartbeat-After").orElse(DEFAULT_PRESENCE_HEARTBEAT);
                if (requestedDelay > 0 && requestedDelay <= Integer.MAX_VALUE) {
                    heartbeatAfter = (int) requestedDelay;
                }
            }
        } catch (NumberFormatException e) {
            logger.debug("Invalid presence heartbeat delay, using " + DEFAULT_PRESENCE_HEARTBEAT + " seconds");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (IOException | SessionUpdateException | RuntimeException e) {
            if (stopped) {
                return;
            }
            logger.error("Failed to update presence (" + e.getClass().getSimpleName() + ")");
        }

        if (scheduleAccountJob(this::updatePresence, Duration.ofSeconds(heartbeatAfter)) != null) {
            logger.debug((updated ? "Presence updated, next heartbeat in " : "Retrying presence update in ")
                + heartbeatAfter + " seconds");
        }
    }

    /**
     * Get the social summary for the current user
     * @return The current social summary
     */
    public SocialSummaryResponse socialSummary() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(Constants.SOCIAL_SUMMARY)
                .header("Authorization", getTokenHeader())
                .header("x-xbl-contract-version", "3")
                .GET()
                .build();
            HttpResponse<String> response = sendXboxRequest(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonObject summary = XboxResponse.JSON.fromJson(response.body(), JsonObject.class);
                long count = summary == null ? -1 : XboxResponse.unsignedInt(summary.get("targetFriendCount"));
                if (count >= 0 && count <= Integer.MAX_VALUE) {
                    return XboxResponse.JSON.fromJson(summary, SocialSummaryResponse.class);
                }
                logger.warn("Xbox social summary did not contain a valid friend count");
            } else {
                logger.warn("Unable to get current friend count, got status " + response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            logger.warn("Unable to get current friend count (" + e.getClass().getSimpleName() + ")");
        }

        return new SocialSummaryResponse(-1, -1, -1, false, false, false, false, "", -1, false, -1, -1, -1, "");
    }

    final String friendCount() {
        int count = socialSummary().targetFriendCount();
        return count < 0 ? "unavailable" : count + "/" + Constants.MAX_FRIENDS;
    }

    /**
     * Warn if the account's online status is hidden, as that hides the session from friends
     */
    private void checkPrivacySettings() {
        HttpRequest privacySettingsRequest = HttpRequest.newBuilder()
            .uri(Constants.PRIVACY_SETTINGS)
            .header("Authorization", getTokenHeader())
            .header("x-xbl-contract-version", "2")
            .GET()
            .build();

        try {
            HttpResponse<String> response = httpClient.send(privacySettingsRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                logger.debug("Unable to check privacy settings, got status " + response.statusCode());
                return;
            }

            PrivacySettingsResponse settings = Constants.GSON.fromJson(response.body(), PrivacySettingsResponse.class);
            if (settings == null || settings.settings() == null) {
                logger.debug("Unable to check privacy settings, unexpected response");
                return;
            }

            for (PrivacySettingsResponse.Setting setting : settings.settings()) {
                if (setting != null && "SharePresence".equals(setting.setting()) && "Blocked".equals(setting.value())) {
                    logger.warn("The privacy setting 'Others can see if you're online' is set to 'Only Me' for " + getGamertag() + ", friends will not see the session in their friends list");
                    logger.warn("Change it to 'Everyone' or 'Friends' at https://www.xbox.com/user/settings/privacy-and-safety");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (JsonParseException | IOException e) {
            logger.debug("Unable to check privacy settings (" + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Get the XUID of the current user
     *
     * @return The XUID of the current user
     */
    public String getXuid() {
        return authManager.getXuid();
    }

    /**
     * Get the Gamertag of the current user
     *
     * @return The Gamertag of the current user
     */
    public String getGamertag() {
        return authManager.getGamertag();
    }

    /**
     * Get the current MC token for the session
     *
     * @return The current MC token
     */
    public String getMCTokenHeader() {
        return minecraftCredential().getAuthorizationHeader();
    }

    /**
     * Get the storage manager for this session manager
     *
     * @return The storage manager
     */
    public StorageManager storageManager() {
        return storageManager;
    }
}
