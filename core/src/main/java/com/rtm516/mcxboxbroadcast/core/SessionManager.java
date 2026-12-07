package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationCancelledException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.exceptions.XboxFriendsException;
import com.rtm516.mcxboxbroadcast.core.models.friend.PeopleResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateSessionRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionProperties;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionSystemProperties;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import org.java_websocket.util.NamedThreadFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Simple manager to authenticate and create sessions on Xbox
 */
public class SessionManager extends SessionManagerCore {
    private static final int MAX_CONCURRENT_LOGINS = 2;
    private static final long INITIAL_LOGIN_RETRY_SECONDS = 30;
    private static final SecureRandom NONCE_RANDOM = new SecureRandom();
    private static final Gson SAVED_SESSIONS_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .setStrictness(Strictness.STRICT)
            .create();

    private final ScheduledExecutorService scheduledThreadPool;
    private final ExecutorService loginExecutor;
    // All reservations and saved ID transactions use this lock. Child connection teardown runs outside it.
    private final Object accountsLock = new Object();
    private final Map<String, SubSessionAccount> subSessions = new HashMap<>();
    private boolean accountsStopping;

    private CoreConfig.FriendSyncConfig friendSyncConfig;
    private Runnable restartCallback;

    private final Map<String, String> nonces;

    private boolean nonceWritePending;
    private Rotation rotation;
    private boolean hideOldSessions;

    private static final class Rotation {
        final String sessionId = UUID.randomUUID().toString();
        String writtenConnectionId;
        SessionProperties writtenProperties;
    }

    /**
     * Create an instance of SessionManager
     *
     * @param storageManager The storage manager to use for storing data
     * @param notificationManager The notification manager to use for sending messages
     * @param logger The logger to use for outputting messages
     */
    public SessionManager(StorageManager storageManager, NotificationManager notificationManager, Logger logger) {
        this(storageManager, notificationManager, logger, newScheduler(),
            Executors.newFixedThreadPool(MAX_CONCURRENT_LOGINS, new NamedThreadFactory("MCXboxBroadcast Login")));
    }

    SessionManager(StorageManager storageManager, NotificationManager notificationManager, Logger logger,
                   ScheduledExecutorService scheduler, ExecutorService loginExecutor) {
        super(storageManager, notificationManager, logger.prefixed("Primary Session"));
        this.scheduledThreadPool = scheduler;
        this.loginExecutor = loginExecutor;
        this.nonces = new HashMap<>();
    }

    private static ScheduledExecutorService newScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(5, new NamedThreadFactory("MCXboxBroadcast Thread"));
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    @Override
    public ScheduledExecutorService scheduledThread() {
        return scheduledThreadPool;
    }

    @Override
    public String getSessionId() {
        return sessionInfo.getSessionId();
    }

    /**
     * Get the current session information
     *
     * @return The current session information
     */
    public ExpandedSessionInfo sessionInfo() {
        return sessionInfo;
    }

    /**
     * Initialize the session manager with the given session information
     *
     * @param sessionInfo      The session information to use
     * @param friendSyncConfig The friend sync configuration to use
     * @throws SessionCreationException If the session failed to create either because it already exists or some other reason
     * @throws SessionUpdateException   If the session data couldn't be set due to some issue
     */
    public boolean init(SessionInfo sessionInfo, CoreConfig.FriendSyncConfig friendSyncConfig) throws SessionCreationException, SessionUpdateException {
        // Keep the session ID if the initial PUT succeeded but handle publication must retry.
        if (this.sessionInfo == null) {
            this.sessionInfo = new ExpandedSessionInfo("", "", sessionInfo);
        } else if (!initialized) {
            this.sessionInfo.setServerDetails(sessionInfo);
        }

        super.init();

        // If we failed to initialize, don't continue with the rest of the setup
        if (!isInitialized()) {
            return false;
        }

        // Set up the auto friend sync
        friendManager().init(friendSyncConfig);
        loadSubSessions(friendSyncConfig);

        if (friendSyncConfig.expiry().enabled()) {
            scheduleAccountPoll(this::expireFriends, 10, friendSyncConfig.expiry().check());
        }

        return isInitialized();
    }

    private static final class SubSessionAccount {
        final String id;
        final StorageManager storage;
        boolean saved;
        LoginAttempt attempt;

        SubSessionAccount(String id, StorageManager storage, boolean saved) {
            this.id = id;
            this.storage = storage;
            this.saved = saved;
        }
    }

    private static final class LoginAttempt {
        ScheduledFuture<?> retry;
        FutureTask<Void> login;
        SubSessionManager child;
        boolean published;
    }

    void loadSubSessions(CoreConfig.FriendSyncConfig config) {
        synchronized (accountsLock) {
            if (accountsStopping) {
                return;
            }
            friendSyncConfig = config;
            try {
                for (String id : savedSubSessions()) {
                    if (!subSessions.containsKey(id)) {
                        startSubSession(new SubSessionAccount(id, storageManager().subSession(id), true));
                    }
                }
            } catch (IOException e) {
                coreLogger.error("Failed to load sub-session list", e);
            }
        }
    }

    private void startSubSession(SubSessionAccount account) {
        if (subSessions.putIfAbsent(account.id, account) != null) {
            return;
        }
        LoginAttempt attempt = new LoginAttempt();
        account.attempt = attempt;
        submitSubSessionLogin(account, attempt, INITIAL_LOGIN_RETRY_SECONDS);
    }

    private void submitSubSessionLogin(SubSessionAccount account, LoginAttempt attempt, long retryDelaySeconds) {
        attempt.login = new FutureTask<>(() -> {
            loginSubSession(account, attempt, retryDelaySeconds);
            return null;
        });
        try {
            loginExecutor.execute(attempt.login);
        } catch (RejectedExecutionException e) {
            retireSubSessionAttempt(account);
            subSessions.remove(account.id, account);
            coreLogger.error("Could not start login for sub-session " + account.id, e);
        }
    }

    private void loginSubSession(SubSessionAccount account, LoginAttempt attempt, long retryDelaySeconds) {
        SubSessionManager child;
        try {
            synchronized (accountsLock) {
                if (!ownsAttempt(account, attempt)) {
                    return;
                }
                child = createSubSession(account.id, account.storage);
                attempt.child = child;
            }

            child.init();
            synchronized (accountsLock) {
                if (!ownsAttempt(account, attempt)) {
                    return;
                }
                if (!child.isInitialized() || Thread.currentThread().isInterrupted()) {
                    throw new SessionCreationException("Sub-session initialization did not complete");
                }
                validateSubSessionId(account.id);
                if (!account.saved) {
                    updateSavedSubSessions(ids -> ids.add(account.id));
                    account.saved = true;
                }
                attempt.published = true;
            }
        } catch (Exception e) {
            failSubSessionLogin(account, attempt, retryDelaySeconds, e);
            return;
        }

        try {
            child.friendManager().init(friendSyncConfig);
            child.queueParentRejoin();
        } finally {
            synchronized (accountsLock) {
                if (ownsAttempt(account, attempt)) {
                    attempt.login = null;
                }
            }
        }
    }

    SubSessionManager createSubSession(String id, StorageManager storage) {
        return new SubSessionManager(id, this, storage, notificationManager(), logger);
    }

    private boolean ownsAttempt(SubSessionAccount account, LoginAttempt attempt) {
        return !accountsStopping && subSessions.get(account.id) == account && account.attempt == attempt;
    }

    private void failSubSessionLogin(SubSessionAccount account, LoginAttempt attempt, long retryDelaySeconds, Exception failure) {
        SubSessionManager child;
        synchronized (accountsLock) {
            if (!ownsAttempt(account, attempt)) {
                return;
            }
            attempt.login = null;
            child = retireSubSessionAttempt(account);
            if (failure instanceof AuthenticationException auth) {
                logger.warn("Sub-session " + account.id + ": " + auth.getMessage());
            }
            if (account.saved) {
                String message = "Failed to create sub-session " + account.id + ", retrying in " + retryDelaySeconds + " seconds";
                if (failure instanceof AuthenticationException) {
                    logger.warn(message);
                } else {
                    logger.error(message, failure);
                }
                scheduleSubSessionRetry(account, retryDelaySeconds);
            } else {
                cleanupAbandonedSubSession(account);
                subSessions.remove(account.id, account);
                logger.warn("Sub-session " + account.id + " didn't finish logging in, removing it");
                if (failure instanceof IOException) {
                    coreLogger.error("Failed to save sub-session " + account.id, failure);
                }
            }
        }
        closeSubSession(child);
    }

    private void scheduleSubSessionRetry(SubSessionAccount account, long retryDelaySeconds) {
        LoginAttempt attempt = new LoginAttempt();
        account.attempt = attempt;
        try {
            attempt.retry = scheduledThreadPool.schedule(() -> {
                synchronized (accountsLock) {
                    if (!ownsAttempt(account, attempt) || attempt.retry == null) {
                        return;
                    }
                    attempt.retry = null;
                    try {
                        if (savedSubSessions().contains(account.id)) {
                            submitSubSessionLogin(account, attempt, Math.min(retryDelaySeconds * 2, 120));
                            return;
                        }
                    } catch (IOException e) {
                        coreLogger.error("Failed to load sub-session list for retry", e);
                    }
                    subSessions.remove(account.id, account);
                }
            }, retryDelaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            subSessions.remove(account.id, account);
            logger.debug("Could not schedule a retry for sub-session " + account.id);
        }
    }

    // Fence writes and cancel work before releasing the reservation or reusing the directory.
    private SubSessionManager retireSubSessionAttempt(SubSessionAccount account) {
        LoginAttempt attempt = account.attempt;
        account.attempt = null;
        if (attempt.retry != null) {
            attempt.retry.cancel(false);
        }
        if (attempt.login != null) {
            attempt.login.cancel(true);
            if (loginExecutor instanceof ThreadPoolExecutor pool) {
                pool.remove(attempt.login);
            }
        }
        if (attempt.child != null) {
            attempt.child.cancelAccountWork();
        }
        return attempt.child;
    }

    private void cleanupAbandonedSubSession(SubSessionAccount account) {
        try {
            account.storage.cleanup();
        } catch (IOException | RuntimeException e) {
            coreLogger.error("Failed to clean up unsaved sub-session " + account.id, e);
        }
    }

    private void closeSubSession(SubSessionManager child) {
        if (child != null) {
            try {
                child.shutdown();
            } catch (RuntimeException e) {
                coreLogger.error("Failed to shut down sub-session", e);
            }
        }
    }

    private void validateSubSessionId(String id) throws IOException {
        StorageManager.validateSubSessionId(id);
        storageManager().subSession(id);
    }

    /**
     * Load the list of saved sub-session IDs from storage
     *
     * @return The saved sub-session IDs
     */
    private Set<String> savedSubSessions() throws IOException {
        Set<String> ids = new LinkedHashSet<>();
        String subSessionsJson = storageManager().subSessions();
        if (subSessionsJson == null) {
            return ids;
        }

        JsonElement list;
        try {
            list = SAVED_SESSIONS_GSON.fromJson(subSessionsJson, JsonElement.class);
        } catch (JsonParseException e) {
            throw new IOException("Invalid saved sub-session JSON", e);
        }
        if (list == null || !list.isJsonArray()) {
            throw new IOException("Saved sub-sessions must be a JSON array");
        }
        for (JsonElement entry : list.getAsJsonArray()) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
                throw new IOException("Saved sub-session IDs must be JSON strings");
            }
            String id = entry.getAsString();
            validateSubSessionId(id);
            ids.add(id);
        }
        return ids;
    }

    /**
     * Modify and save the list of saved sub-session IDs while holding the account lock.
     *
     * @param update The change to make to the list
     * @return If the update changed the list
     */
    private boolean updateSavedSubSessions(Predicate<Set<String>> update) throws IOException {
        Set<String> ids = savedSubSessions();
        if (!update.test(ids)) {
            return false;
        }

        storageManager().subSessions(SAVED_SESSIONS_GSON.toJson(ids));
        return true;
    }

    @Override
    protected void onSessionCreated() {
        for (SubSessionManager child : activeSubSessions().values()) {
            child.scheduleAccountJob(child::queueParentRejoin, Duration.ZERO);
        }
    }

    Map<String, SubSessionManager> activeSubSessions() {
        synchronized (accountsLock) {
            Map<String, SubSessionManager> active = new HashMap<>();
            for (SubSessionAccount account : subSessions.values()) {
                if (account.attempt.published && account.attempt.child.isInitialized()) {
                    active.put(account.id, account.attempt.child);
                }
            }
            return active;
        }
    }

    ExpandedSessionInfo.Publication publication() {
        ExpandedSessionInfo info = sessionInfo;
        return info == null ? null : info.publication();
    }

    @Override
    protected boolean handleFriendship() {
        // Don't do anything as we are the main session
        return false;
    }

    /**
     * Remove friends that haven't joined in a while from all accounts
     * Joins are only seen by the primary session, so it handles expiry for the sub-sessions too
     */
    private void expireFriends() {
        // Wait until every sub-session has logged in, otherwise we can't tell which friends are our own accounts
        List<SessionManagerCore> accounts = new ArrayList<>();
        accounts.add(this);
        synchronized (accountsLock) {
            var active = activeSubSessions();
            if (active.size() != subSessions.size()) {
                return;
            }
            accounts.addAll(active.values());
        }

        StorageManager.PlayerHistoryStorage playerHistory = storageManager().playerHistory();
        Instant expiry = Instant.now().minusSeconds(TimeUnit.DAYS.toSeconds(friendSyncConfig.expiry().days()));

        // Find the expired players before removing any, as removing a friend clears their history
        // If any account fails we skip removing anyone, so they are removed from all accounts together on the next check
        Map<SessionManagerCore, List<PeopleResponse.Person>> friends = new HashMap<>();
        Set<String> expired = new HashSet<>();
        try {
            // Our own accounts never join, so don't expire them
            Set<String> ownXuids = new HashSet<>();
            for (SessionManagerCore account : accounts) {
                ownXuids.add(account.getXuid());
            }
            for (SessionManagerCore account : accounts) {
                List<PeopleResponse.Person> accountFriends = account.friendManager().get();
                friends.put(account, accountFriends);

                for (PeopleResponse.Person friend : accountFriends) {
                    // Ignore accounts managed by us and already flagged as expired accounts
                    if (ownXuids.contains(friend.xuid) || expired.contains(friend.xuid)) {
                        continue;
                    }

                    // Start tracking new friends and check if existing friends have expired
                    Instant lastSeen = playerHistory.lastSeen(friend.xuid);
                    if (lastSeen == null) {
                        playerHistory.lastSeen(friend.xuid, Instant.now());
                    } else if (lastSeen.isBefore(expiry)) {
                        expired.add(friend.xuid);
                    }
                }
            }
        } catch (AuthenticationException e) {
            logger.warn(e.getMessage());
            return;
        } catch (XboxFriendsException | IOException e) {
            logger.error("Failed to check friends for expiry", e);
            return;
        }

        // Remove them from every account they are friends with
        friends.forEach((account, accountFriends) -> {
            for (PeopleResponse.Person friend : accountFriends) {
                if (expired.contains(friend.xuid)) {
                    account.logger.info("Removing player " + friend.gamertag + " (" + friend.xuid + ") from friends due to inactivity");
                    account.friendManager().remove(friend.xuid, friend.gamertag);
                }
            }
        });
    }

    /**
     * Update the current session with new information
     *
     * @param sessionInfo The information to update the session with
     * @throws SessionUpdateException If the update failed
     */
    public void updateSession(SessionInfo sessionInfo) throws SessionUpdateException {
        tryUpdateSession(sessionInfo);
    }

    /** Returns whether Xbox acknowledged a write. Recovery and cooldown can skip a scheduled write. */
    public synchronized boolean tryUpdateSession(SessionInfo sessionInfo) throws SessionUpdateException {
        if (this.sessionInfo == null || isStopped()) {
            return false;
        }
        if (initialized && sessionInfo.getHostName().isEmpty()) {
            sessionInfo = sessionInfo.copy();
            sessionInfo.setHostName(getGamertag());
        }
        this.sessionInfo.updateSessionInfo(sessionInfo);
        if (!checkConnection()) {
            return false;
        }
        writeSession();
        return true;
    }

    @Override
    public synchronized void updateNonces() throws SessionUpdateException {
        ensureSessionApiReady();
        HttpResponse<String> response = readSession(getSessionId());
        checkSessionApiRateLimit(response, "Xbox session membership read");
        if (response.statusCode() != 200) {
            throw new SessionUpdateException("Unable to read Xbox membership, got status " + response.statusCode());
        }

        Roster roster = readRoster(response.body());
        Set<String> players = roster.xuids();
        players.remove(sessionInfo.getXuid());
        if (!nonces.keySet().equals(players)) {
            nonceWritePending = true;
            nonces.keySet().retainAll(players);
            for (String xuid : players) {
                nonces.computeIfAbsent(xuid, ignored -> {
                    byte[] nonce = new byte[8];
                    NONCE_RANDOM.nextBytes(nonce);
                    return HexFormat.of().formatHex(nonce);
                });
            }
        }

        if (nonceWritePending) {
            writeSession();
        } else {
            checkMemberCount(roster.count());
        }
    }

    private HttpResponse<String> readSession(String sessionId) throws SessionUpdateException {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(Constants.CREATE_SESSION.formatted(sessionId)))
            .header("Authorization", sessionAuthorization())
            .header("x-xbl-contract-version", "107")
            .GET()
            .build();
        try {
            return sendXboxRequest(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionUpdateException("Interrupted while reading Xbox session membership", e);
        } catch (IOException e) {
            throw new SessionUpdateException("Failed to read Xbox session membership", e);
        }
    }

    private record Roster(Set<String> xuids, int count) { }

    private static Roster readRoster(String body) throws SessionUpdateException {
        JsonObject session;
        try {
            session = XboxResponse.JSON.fromJson(body, JsonObject.class);
        } catch (JsonParseException e) {
            throw new SessionUpdateException("Invalid Xbox session membership JSON");
        }
        JsonObject members = session == null ? null : XboxResponse.object(session.get("members"));
        if (members == null) {
            throw new SessionUpdateException("Xbox session response did not contain a membership object");
        }
        Set<String> xuids = new HashSet<>();
        for (JsonElement entry : members.asMap().values()) {
            JsonObject member = XboxResponse.object(entry);
            JsonObject constants = member == null ? null : XboxResponse.object(member.get("constants"));
            JsonObject system = constants == null ? null : XboxResponse.object(constants.get("system"));
            String xuid = system == null ? null : XboxResponse.string(system.get("xuid"));
            if (!isXuid(xuid)) {
                throw new SessionUpdateException("Xbox session response contained an invalid member");
            }
            xuids.add(xuid);
        }
        return new Roster(xuids, members.size());
    }

    private static boolean isXuid(String xuid) {
        if (xuid == null || !xuid.matches("[1-9][0-9]{0,19}")) {
            return false;
        }
        try {
            Long.parseUnsignedLong(xuid);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    @Override
    protected synchronized void writeSession() throws SessionUpdateException {
        nonceWritePending = true;
        Roster roster = writeSession(getSessionId(), new CreateSessionRequest(sessionInfo, nonces));
        nonceWritePending = false;
        checkMemberCount(roster.count());
    }

    private Roster writeSession(String sessionId, CreateSessionRequest request) throws SessionUpdateException {
        return readRoster(updateSessionInternal(Constants.CREATE_SESSION.formatted(sessionId), request));
    }

    /**
     * Queue a session rotation if the session is close to the member limit
     *
     * @param members The current number of session members
     */
    private void checkMemberCount(int members) {
        if (members < Constants.ROTATE_MEMBER_COUNT || rotation != null) {
            return;
        }

        logger.info("Rotating session due to " + members + "/30 members");
        rotation = new Rotation();
        scheduleSessionTask(this::rotateSession, Duration.ZERO);
    }

    /**
     * Swap to a new session and activity handle without recreating the websocket or NetherNet connections
     * Keep the same staged session across retries, including when only its handle is missing.
     */
    private synchronized void rotateSession() {
        if (!checkConnection()) {
            scheduleSessionTask(this::rotateSession, sessionRetryDelay());
            return;
        }
        Rotation staged = rotation;
        String oldSessionId = getSessionId();
        try {
            String connectionId = sessionInfo.getConnectionId();
            CreateSessionRequest replacement = new CreateSessionRequest(sessionInfo, Map.of());
            if (!Objects.equals(connectionId, staged.writtenConnectionId) || !replacement.properties.equals(staged.writtenProperties)) {
                writeSession(staged.sessionId, replacement);
                staged.writtenConnectionId = connectionId;
                staged.writtenProperties = replacement.properties;
            }
            String handleId = createActivityHandle(staged.sessionId);
            sessionInfo.publishReference(staged.sessionId, handleId);
            nonces.clear();
            nonceWritePending = false;
            rotation = null;

            logger.info("Rotated Xbox LIVE broadcast session");
            onSessionCreated();
            requestMembershipUpdate();
            scheduleSessionTask(() -> closeSession(oldSessionId), Constants.ROTATE_GRACE_PERIOD);
        } catch (SessionCreationException | SessionUpdateException e) {
            logger.warn("Session rotation pending: " + e.getMessage());
            scheduleSessionTask(this::rotateSession, sessionRetryDelay(e));
        }
    }

    /**
     * Close an old session so no new members can join it, as its members still show it to their friends
     *
     * @param sessionId The id of the session to close
     */
    private synchronized void closeSession(String sessionId) {
        try {
            Map<String, Object> properties = new HashMap<>();
            properties.put("system", new SessionSystemProperties(true));

            if (hideOldSessions) {
                properties.put("custom", Map.of(
                    "BroadcastSetting", 1,
                    "Joinability", "invite_only"
                ));
            }

            int status = putSession(Constants.CREATE_SESSION.formatted(sessionId), Map.of("properties", properties)).statusCode();
            if (status != 200 && status != 201 && status != 204 && status != 404 && status != 410) {
                throw new SessionUpdateException("Xbox returned status " + status);
            }
            logger.debug("Old Xbox session is closed");
        } catch (SessionUpdateException e) {
            logger.warn("Old Xbox session close pending: " + e.getMessage());
            scheduleSessionTask(() -> closeSession(sessionId), sessionRetryDelay(e));
        }
    }

    /**
     * Stop the current session and close the websocket
     */
    @Override
    public void shutdown() {
        List<SubSessionManager> children = new ArrayList<>();
        synchronized (accountsLock) {
            if (accountsStopping) {
                return;
            }
            accountsStopping = true;
            for (SubSessionAccount account : subSessions.values()) {
                SubSessionManager child = retireSubSessionAttempt(account);
                if (child != null) {
                    children.add(child);
                }
                if (!account.saved) {
                    logger.warn("Sub-session " + account.id + " didn't finish logging in, removing it");
                    cleanupAbandonedSubSession(account);
                }
            }
            subSessions.clear();
            loginExecutor.shutdownNow();
        }
        try {
            super.shutdown();
        } finally {
            try {
                children.forEach(this::closeSubSession);
            } finally {
                scheduledThreadPool.shutdownNow();
            }
        }
    }

    /**
     * Write shareable summaries for the current session and last activity response.
     */
    public void dumpSession() {
        // Run off the calling thread as this makes web requests
        scheduleSessionTask(() -> {
            try {
                storageManager().lastSessionResponse(lastSessionResponse());
            } catch (IOException e) {
                logger.error("Error writing the last-session summary");
            }

            Map<String, Object> summary = new HashMap<>();
            summary.put("membershipAvailable", false);
            try {
                ensureSessionApiReady();
                ExpandedSessionInfo.Publication published = publication();
                if (published != null && published.handleId() != null) {
                    HttpResponse<String> response = readSession(published.sessionId());
                    summary.put("status", response.statusCode());
                    checkSessionApiRateLimit(response, "Xbox session diagnostic read");
                    if (response.statusCode() == 200) {
                        summary.put("memberCount", readRoster(response.body()).count());
                        summary.put("membershipAvailable", true);
                    }
                }
            } catch (SessionUpdateException e) {
                logger.debug("Current membership unavailable for the session summary: " + e.getMessage());
            }
            try {
                storageManager().currentSessionResponse(Constants.GSON.toJson(summary));
            } catch (IOException e) {
                logger.error("Error writing the current-session summary");
            }
        }, Duration.ZERO);
    }

    /**
     * Create a sub-session for the given ID
     * The login happens in the background so this doesn't block the calling thread
     *
     * @param id The ID of the sub-session to create
     */
    public void addSubSession(String id) {
        synchronized (accountsLock) {
            try {
                validateSubSessionId(id);
                if (accountsStopping || friendSyncConfig == null) {
                    coreLogger.warn("The Xbox session is not ready.");
                    return;
                }
                SubSessionAccount account = subSessions.get(id);
                if (account != null) {
                    coreLogger.error(account.attempt.published ? "Sub-session already exists with that ID"
                        : "Sub-session with that ID is already being created");
                    return;
                }

                boolean saved = savedSubSessions().contains(id);
                StorageManager storage = storageManager().subSession(id);
                coreLogger.info("Starting login for sub-session " + id + "...");
                startSubSession(new SubSessionAccount(id, storage, saved));
            } catch (IOException e) {
                coreLogger.error("Failed to open sub-session storage", e);
            }
        }
    }

    /**
     * Remove a sub-session for the given ID
     * This also cancels the login if the sub-session hasn't finished logging in
     *
     * @param id The ID of the sub-session to remove
     */
    public void removeSubSession(String id) {
        try {
            validateSubSessionId(id);
        } catch (IOException e) {
            coreLogger.error("Failed to open sub-session storage", e);
            return;
        }

        synchronized (accountsLock) {
            if (!accountsStopping) {
                SubSessionAccount expected = subSessions.get(id);
                scheduleAccountJob(() -> removeSubSession(id, expected), Duration.ZERO);
            }
        }
    }

    private void removeSubSession(String id, SubSessionAccount expected) {
        SubSessionManager child = null;
        try {
            synchronized (accountsLock) {
                if (accountsStopping || subSessions.get(id) != expected) {
                    return;
                }
                StorageManager storage = expected == null ? storageManager().subSession(id) : expected.storage;
                // A failed read or save leaves the running account and its cache intact.
                boolean wasSaved = updateSavedSubSessions(ids -> ids.remove(id));
                if (expected == null && !wasSaved) {
                    coreLogger.error("Sub-session does not exist with that ID");
                    return;
                }
                if (expected != null) {
                    child = retireSubSessionAttempt(expected);
                    subSessions.remove(id, expected);
                }
                storage.cleanup();
            }
        } catch (IOException | RuntimeException e) {
            coreLogger.error("Failed to remove sub-session " + id, e);
            return;
        } finally {
            closeSubSession(child);
        }
        coreLogger.info("Removed sub-session with ID " + id);
    }

    /**
     * List all sessions and their information
     */
    public void listSessions() {
        coreLogger.info("Loading status of sessions...");

        // Run off the calling thread as this makes web requests
        scheduleAccountJob(() -> {
            List<String> messages = new ArrayList<>();

            messages.add("Primary Session:");
            messages.add(" - Gamertag: " + getGamertag());
            messages.add("   Friends: " + friendCount());

            var active = activeSubSessions();
            if (!active.isEmpty()) {
                messages.add("Sub-sessions: (" + active.size() + ")");
                for (Map.Entry<String, SubSessionManager> subSession : active.entrySet()) {
                    SubSessionManager child = subSession.getValue();
                    try {
                        String gamertag = child.getGamertag();
                        String friends = child.friendCount();
                        if (child.isInitialized()) {
                            messages.add(" - ID: " + subSession.getKey());
                            messages.add("   Gamertag: " + gamertag);
                            messages.add("   Friends: " + friends);
                        }
                    } catch (AuthenticationCancelledException e) {
                        if (!child.isStopped()) {
                            throw e;
                        }
                    }
                }
            } else {
                messages.add("No sub-sessions");
            }

            for (String message : messages) {
                coreLogger.info(message);
            }
        }, Duration.ZERO);
    }

    /**
     * Apply the session settings from the config
     *
     * @param sessionConfig The session config to apply
     */
    public void setSessionConfig(CoreConfig.SessionConfig sessionConfig) {
        this.hideOldSessions = sessionConfig.hideOldSessions();
        this.allowIpv6 = sessionConfig.allowIpv6();
    }

    /**
     * Set the callback to run when the session manager needs to be restarted
     *
     * @param restart The callback to run
     */
    public void restartCallback(Runnable restart) {
        this.restartCallback = restart;
    }

    /**
     * Restart the session manager
     */
    public void restart() {
        if (restartCallback != null) {
            restartCallback.run();
        } else {
            logger.error("No restart callback set");
        }
    }
}
