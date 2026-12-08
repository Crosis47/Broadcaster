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
import java.util.LinkedHashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Simple manager to authenticate and create sessions on Xbox
 */
public class SessionManager extends SessionManagerCore {
    private static final int MAX_CONCURRENT_LOGINS = 2;
    private static final long INITIAL_LOGIN_RETRY_SECONDS = 30;
    private static final ThreadLocal<Boolean> ACCOUNT_WORKER = new ThreadLocal<>();
    private static final SecureRandom NONCE_RANDOM = new SecureRandom();
    private static final Gson SAVED_SESSIONS_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .setStrictness(Strictness.STRICT)
            .create();

    private final ScheduledExecutorService scheduledThreadPool;
    private final ExecutorService loginExecutor;
    private final CompletableFuture<Void> shutdownComplete = new CompletableFuture<>();
    // All reservations and saved ID transactions use this lock. Child connection teardown runs outside it.
    private final Object accountsLock = new Object();
    private final Map<String, SubSessionAccount> subSessions = new HashMap<>();
    private boolean accountsStopping;
    private volatile long accountsRevision;
    private final Set<String> pendingExpiry = ConcurrentHashMap.newKeySet();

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
            Executors.newFixedThreadPool(MAX_CONCURRENT_LOGINS, accountThreadFactory("MCXboxBroadcast Login")));
    }

    SessionManager(StorageManager storageManager, NotificationManager notificationManager, Logger logger,
                   ScheduledExecutorService scheduler, ExecutorService loginExecutor) {
        super(storageManager, notificationManager, logger.prefixed("Primary Session"));
        this.scheduledThreadPool = scheduler;
        this.loginExecutor = loginExecutor;
        this.nonces = new HashMap<>();
    }

    private static ScheduledExecutorService newScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(5, accountThreadFactory("MCXboxBroadcast Thread"));
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static ThreadFactory accountThreadFactory(String name) {
        ThreadFactory factory = new NamedThreadFactory(name);
        return task -> factory.newThread(() -> {
            ACCOUNT_WORKER.set(true);
            try {
                task.run();
            } finally {
                ACCOUNT_WORKER.remove();
            }
        });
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
        accountsRevision++;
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
            if (account.saved) {
                scheduleSubSessionRetry(account, retryDelaySeconds);
            } else {
                retireSubSessionAttempt(account);
                subSessions.remove(account.id, account);
            }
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
                    Set<String> saved = savedSubSessions();
                    if (saved.add(account.id)) {
                        saveSubSessions(saved);
                    }
                    account.saved = true;
                }
                attempt.published = true;
                accountsRevision++;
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
                        scheduleSubSessionRetry(account, Math.min(retryDelaySeconds * 2, 120));
                        return;
                    }
                    subSessions.remove(account.id, account);
                    accountsRevision++;
                }
            }, retryDelaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            logger.debug("Could not schedule a retry for sub-session " + account.id);
        }
    }

    // Fence writes and cancel work before releasing the reservation or reusing the directory.
    private SubSessionManager retireSubSessionAttempt(SubSessionAccount account) {
        LoginAttempt attempt = account.attempt;
        account.attempt = null;
        accountsRevision++;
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
            friendManager().cancelRequester(attempt.child);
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

    private void saveSubSessions(Set<String> ids) throws IOException {
        storageManager().subSessions(SAVED_SESSIONS_GSON.toJson(ids));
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

    private record FriendAccounts(long revision, List<SessionManagerCore> members) {}

    private FriendAccounts friendAccounts() throws IOException {
        synchronized (accountsLock) {
            if (accountsStopping || isStopped()) {
                return null;
            }
            var active = activeSubSessions();
            // Until every desired account is active, neither its XUID nor its roster is authoritative.
            if (active.size() != subSessions.size() || !active.keySet().containsAll(savedSubSessions())) {
                return null;
            }
            List<SessionManagerCore> accounts = new ArrayList<>();
            accounts.add(this);
            accounts.addAll(active.values());
            return new FriendAccounts(accountsRevision, List.copyOf(accounts));
        }
    }

    private boolean stillCurrent(FriendAccounts accounts) {
        return accounts.revision() == accountsRevision
            && accounts.members().stream().noneMatch(SessionManagerCore::isStopped);
    }

    /** The primary coordinates expiry using activity shared by all accounts. */
    void expireFriends() {
        var config = friendSyncConfig;
        if (config == null || !config.expiry().enabled()) {
            return;
        }
        Instant now = Instant.now();
        Instant cutoff = now.minusSeconds(TimeUnit.DAYS.toSeconds(config.expiry().days()));
        var history = storageManager().playerHistory();
        try {
            FriendAccounts accounts = friendAccounts();
            if (accounts == null) {
                return;
            }
            Set<String> ownXuids = new HashSet<>();
            for (SessionManagerCore account : accounts.members()) {
                ownXuids.add(account.getXuid());
            }

            Map<String, Map<SessionManagerCore, String>> friends = new LinkedHashMap<>();
            for (SessionManagerCore account : accounts.members()) {
                for (PeopleResponse.Person friend : account.friendManager().get()) {
                    if (!ownXuids.contains(friend.xuid)) {
                        friends.computeIfAbsent(friend.xuid, xuid -> new LinkedHashMap<>()).put(account, friend.gamertag);
                    }
                }
            }
            for (var entry : friends.entrySet()) {
                if (!stillCurrent(accounts)) {
                    return;
                }
                String xuid = entry.getKey();
                if (pendingExpiry.contains(xuid)) {
                    continue;
                }
                Instant activity = history.observe(xuid, now);
                if (activity != null && activity.isBefore(cutoff) && pendingExpiry.add(xuid)) {
                    expireFriend(accounts, xuid, entry.getValue(), activity);
                }
            }
        } catch (AuthenticationException e) {
            logger.warn(e.getMessage());
        } catch (XboxFriendsException | IOException e) {
            logger.error("Failed to check friends for expiry", e);
        }
    }

    private void expireFriend(FriendAccounts accounts, String xuid, Map<SessionManagerCore, String> targets, Instant activity) {
        var history = storageManager().playerHistory();
        var outcomes = targets.entrySet().stream()
            .map(target -> target.getKey().friendManager().expire(xuid, target.getValue(),
                () -> stillCurrent(accounts) && activity.equals(history.lastSeen(xuid))))
            .toList();
        CompletableFuture.allOf(outcomes.toArray(CompletableFuture<?>[]::new)).thenRun(() -> {
            if (outcomes.stream().allMatch(outcome -> outcome.join() == FriendManager.MutationOutcome.APPLIED)) {
                if (scheduleAccountJob(() -> {
                    try {
                        clearFriendHistory(accounts, xuid, activity);
                    } finally {
                        pendingExpiry.remove(xuid);
                    }
                }, Duration.ZERO) != null) {
                    return;
                }
            }
            pendingExpiry.remove(xuid);
        });
    }

    @Override
    void onManualFriendRemoved(String xuid, Instant previousActivity) {
        checkManualRemoval(this, xuid, previousActivity);
    }

    void checkManualRemoval(SessionManagerCore source, String xuid, Instant previousActivity) {
        scheduleAccountJob(() -> {
            try {
                FriendAccounts accounts = friendAccounts();
                if (accounts == null || !accounts.members().contains(source)) {
                    return;
                }
                for (SessionManagerCore account : accounts.members()) {
                    if (account != source && account.friendManager().get().stream().anyMatch(friend -> xuid.equals(friend.xuid))) {
                        return;
                    }
                }
                clearFriendHistory(accounts, xuid, previousActivity);
            } catch (AuthenticationException | XboxFriendsException | IOException e) {
                logger.warn("Could not verify all friendships after removing " + xuid);
            }
        }, Duration.ZERO);
    }

    private void clearFriendHistory(FriendAccounts accounts, String xuid, Instant activity) {
        synchronized (accountsLock) {
            if (!accountsStopping && stillCurrent(accounts)) {
                try {
                    storageManager().playerHistory().clearIfLastSeen(xuid, activity);
                } catch (IOException e) {
                    logger.error("Failed to clear player history for " + xuid, e);
                }
            }
        }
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
            if (!XboxResponse.isXuid(xuid)) {
                throw new SessionUpdateException("Xbox session response contained an invalid member");
            }
            xuids.add(xuid);
        }
        return new Roster(xuids, members.size());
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
        boolean initiate;
        synchronized (accountsLock) {
            initiate = !accountsStopping;
            if (initiate) {
                accountsStopping = true;
                accountsRevision++;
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
        }
        if (!initiate) {
            if (ACCOUNT_WORKER.get() == null) {
                shutdownComplete.join();
            }
            return;
        }

        try {
            super.shutdown();
        } finally {
            try {
                children.forEach(this::closeSubSession);
            } finally {
                scheduledThreadPool.shutdownNow();
                if (ACCOUNT_WORKER.get() != null) {
                    // An account worker must return before its own executor can terminate.
                    new Thread(this::finishShutdown, "MCXboxBroadcast Shutdown").start();
                } else {
                    finishShutdown();
                }
            }
        }
    }

    private void finishShutdown() {
        boolean interrupted = false;
        try {
            for (ExecutorService executor : List.of(loginExecutor, scheduledThreadPool)) {
                while (!executor.isTerminated()) {
                    try {
                        executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
            if (storageManager() != null) {
                storageManager().close();
            }
        } catch (IOException e) {
            logger.error("Failed to close session storage", e);
        } finally {
            shutdownComplete.complete(null);
            if (interrupted) {
                Thread.currentThread().interrupt();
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
                if (!saved && storage.removalPending()) {
                    coreLogger.error("Cleanup is pending for sub-session " + id + ". Run remove again before adding it.");
                    return;
                }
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
                Set<String> saved = savedSubSessions();
                boolean wasSaved = saved.remove(id);
                if (expected == null && !wasSaved && !storage.removalPending()) {
                    coreLogger.error("Sub-session does not exist with that ID");
                    return;
                }
                // Keep the saved list authoritative if this write fails or the process stops here.
                storage.markRemovalPending();
                if (wasSaved) {
                    saveSubSessions(saved);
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
