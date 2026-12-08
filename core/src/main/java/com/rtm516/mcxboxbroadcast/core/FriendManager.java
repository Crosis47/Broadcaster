package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationCancelledException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.exceptions.XboxFriendsException;
import com.rtm516.mcxboxbroadcast.core.models.friend.FriendModifyResponse;
import com.rtm516.mcxboxbroadcast.core.models.friend.PeopleResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateHandleRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionRef;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;

public class FriendManager {
    private static final int MAX_ATTEMPTS = 4;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private enum Operation { ADD, REMOVE }

    enum MutationOutcome { APPLIED, FAILED, SUPERSEDED, CANCELLED }

    @FunctionalInterface
    interface ExpiryCheck {
        boolean stillExpired() throws IOException;
    }

    private record Target(String xuid, String gamertag) {
        @Override
        public String toString() {
            return gamertag + " (" + xuid + ")";
        }
    }

    private static final class Intent {
        final Target target;
        final Operation operation;
        final SessionManagerCore requester;
        final long sequence;
        final CompletableFuture<MutationOutcome> outcome = new CompletableFuture<>();
        final ExpiryCheck expiryCheck;
        boolean checking;
        boolean restricted;
        int failures;
        Long retryAt;

        Intent(Target target, Operation operation, SessionManagerCore requester, long sequence) {
            this(target, operation, requester, sequence, null);
        }

        Intent(Target target, Operation operation, SessionManagerCore requester, long sequence, ExpiryCheck expiryCheck) {
            this.target = target;
            this.operation = operation;
            this.requester = requester;
            this.sequence = sequence;
            this.expiryCheck = expiryCheck;
        }
    }

    private final HttpClient httpClient;
    private final Logger logger;
    private final SessionManagerCore sessionManager;

    // Queue, deadlines and cache are published under this monitor. Network I/O runs outside it.
    private final Map<String, Intent> intents = new LinkedHashMap<>();
    private final Map<Operation, Long> limits = new EnumMap<>(Operation.class);
    private final Set<String> suppressedRequests = new HashSet<>();
    private final Map<String, Long> pendingAddCooldowns = new HashMap<>();
    private long intentSequence;
    private ScheduledFuture<?> drainTask;
    private long drainDeadline;
    private long drainTicket;
    private boolean draining;
    private boolean pollRequested;
    private Long pollRetryAt;
    private int pollFailures;
    private boolean initialized;
    private boolean autoFriend = true;
    private volatile boolean initialInvite;

    // The JSON rows are private and never edited. Each caller gets its own public, mutable DTOs.
    private List<JsonObject> lastFriendCache;
    private long readSequence;
    private long cacheRead;
    private long mutationVersion;

    public FriendManager(HttpClient httpClient, Logger logger, SessionManagerCore sessionManager) {
        this.httpClient = httpClient;
        this.logger = logger;
        this.sessionManager = sessionManager;
    }

    /**
     * Fetch a validated list of friends from Xbox Live.
     *
     * @throws XboxFriendsException If Xbox Live did not return an available friend list
     */
    public List<PeopleResponse.Person> get() throws XboxFriendsException {
        long read;
        long version;
        synchronized (this) {
            read = ++readSequence;
            version = mutationVersion;
        }
        try {
            HttpResponse<String> response = send(peopleRequest(Constants.FRIENDS, "7").GET().build());
            requireReadSuccess(response);
            List<JsonObject> rows = peopleRows(response.body());
            List<PeopleResponse.Person> people = decodePeople(rows);
            synchronized (this) {
                if (isCancelled() || version != mutationVersion || read < cacheRead) {
                    throw new XboxFriendsException("Friend list read was superseded or cancelled");
                }
                lastFriendCache = rows;
                cacheRead = read;
            }
            return people;
        } catch (IOException | InterruptedException | JsonParseException e) {
            throw new XboxFriendsException("Could not read Xbox friends: " + e.getMessage());
        }
    }

    public List<PeopleResponse.Person> lastFriendCache() throws XboxFriendsException {
        List<JsonObject> snapshot;
        synchronized (this) {
            snapshot = lastFriendCache;
        }
        return snapshot == null ? get() : decodePeople(snapshot);
    }

    public synchronized void add(String xuid, String gamertag) {
        enqueue(new Target(xuid, gamertag), Operation.ADD);
    }

    public synchronized void remove(String xuid, String gamertag) {
        if (gamertag == null && lastFriendCache != null) {
            gamertag = lastFriendCache.stream()
                .filter(row -> XboxResponse.string(row.get("xuid")).equals(xuid))
                .map(row -> XboxResponse.string(row.get("gamertag")))
                .filter(name -> name != null)
                .findFirst().orElse(null);
        }
        enqueue(new Target(xuid, gamertag == null ? "Unknown" : gamertag), Operation.REMOVE);
    }

    synchronized CompletableFuture<MutationOutcome> expire(String xuid, String gamertag, ExpiryCheck check) {
        if (isCancelled()) {
            return CompletableFuture.completedFuture(MutationOutcome.CANCELLED);
        }
        if (intents.containsKey(xuid)) {
            return CompletableFuture.completedFuture(MutationOutcome.SUPERSEDED);
        }
        Target target = new Target(xuid, gamertag == null ? "Unknown" : gamertag);
        Intent intent = new Intent(target, Operation.REMOVE, sessionManager, ++intentSequence, check);
        intents.put(xuid, intent);
        callInternalProcess();
        return intent.outcome;
    }

    private void enqueue(Target target, Operation operation) {
        if (isCancelled()) {
            return;
        }
        if (!XboxResponse.isXuid(target.xuid())) {
            throw new IllegalArgumentException("Invalid Xbox user ID");
        }
        Intent current = intents.get(target.xuid());
        if (current == null || current.operation != operation || current.checking || current.restricted || current.expiryCheck != null
                || current.requester != sessionManager) {
            replaceIntent(new Intent(target, operation, sessionManager, ++intentSequence));
        }
        callInternalProcess();
    }

    private void replaceIntent(Intent intent) {
        Intent previous = intents.put(intent.target.xuid(), intent);
        if (previous != null) {
            previous.outcome.complete(MutationOutcome.SUPERSEDED);
        }
    }

    private void finish(Intent intent, MutationOutcome outcome) {
        intents.remove(intent.target.xuid(), intent);
        intent.outcome.complete(outcome);
    }

    synchronized void cancelRequester(SessionManagerCore requester) {
        for (Intent intent : List.copyOf(intents.values())) {
            if (requester == sessionManager || intent.requester == requester) {
                finish(intent, MutationOutcome.CANCELLED);
            }
        }
        callInternalProcess();
    }

    /**
     * Check the Xbox relationship and enqueue an add when needed.
     *
     * @throws XboxFriendsException If the relationship could not be determined
     */
    public boolean addIfRequired(String xuid, String gamertag) throws XboxFriendsException {
        return addIfRequired(xuid, gamertag, sessionManager);
    }

    boolean addIfRequired(String xuid, String gamertag, SessionManagerCore requester) throws XboxFriendsException {
        if (!XboxResponse.isXuid(xuid)) {
            throw new XboxFriendsException("Invalid Xbox user ID");
        }
        Intent intent;
        synchronized (this) {
            if (requester.isStopped() || isCancelled()) {
                return false;
            }
            Intent previous = intents.get(xuid);
            if (previous != null && previous.operation == Operation.ADD && !previous.requester.isStopped()) {
                return false;
            }
            intent = new Intent(new Target(xuid, gamertag), Operation.ADD, requester, ++intentSequence);
            replaceIntent(intent);
            if (previous != null && previous.operation == Operation.REMOVE) {
                // An in-flight remove can change the relationship after a status read.
                callInternalProcess();
                return true;
            }
            intent.checking = true;
        }

        try {
            URI uri = URI.create(Constants.PEOPLE.formatted(xuid));
            HttpResponse<String> response = send(peopleRequest(uri, "3").GET().build());
            requireReadSuccess(response);
            JsonObject status = responseObject(response.body());
            validateTarget(status, xuid);
            boolean isFriend = requiredBoolean(status, "isFriend");
            synchronized (this) {
                if (!isCurrent(intent)) {
                    return false;
                }
                if (isFriend) {
                    finish(intent, MutationOutcome.APPLIED);
                    return false;
                }
                intent.checking = false;
                callInternalProcess();
                return true;
            }
        } catch (IOException | InterruptedException | JsonParseException e) {
            throw new XboxFriendsException("Could not check Xbox friendship for " + xuid + ": " + e.getMessage());
        } finally {
            synchronized (this) {
                if (intent.checking) {
                    finish(intent, MutationOutcome.CANCELLED);
                }
            }
        }
    }

    public synchronized void init(CoreConfig.FriendSyncConfig config) {
        if (initialized || isCancelled()) {
            return;
        }
        initialized = true;
        initialInvite = config.initialInvite();
        autoFriend = config.autoFriend();
        if (autoFriend) {
            long interval = config.updateInterval();
            sessionManager.scheduleAccountPoll(this::acceptPendingFriendRequests, interval, interval);
            // Keep the initial trigger owned by the account as well as its drain.
            sessionManager.scheduleAccountJob(this::acceptPendingFriendRequests, Duration.ZERO);
        } else {
            pollRequested = false;
            callInternalProcess();
        }
    }

    /** Signal that Xbox's pending friend requests should be refreshed. */
    public synchronized void acceptPendingFriendRequests() {
        if (autoFriend && !isCancelled()) {
            pollRequested = true;
            callInternalProcess();
        }
    }

    private void callInternalProcess() {
        if (draining || isCancelled()) {
            return;
        }
        long now = sessionManager.nanoTime();
        long delay = pollRequested ? remaining(pollRetryAt, now) : Long.MAX_VALUE;
        for (Intent intent : intents.values()) {
            if (!intent.checking && !intent.requester.isStopped()) {
                delay = Math.min(delay, readyIn(intent, now));
            }
        }
        if (drainTask != null && (delay == Long.MAX_VALUE || drainDeadline - now > delay)) {
            sessionManager.cancelPendingAccountJob(drainTask);
            drainTask = null;
            drainTicket++;
        }
        if (delay == Long.MAX_VALUE || drainTask != null) {
            return;
        }
        long ticket = ++drainTicket;
        drainDeadline = now + delay;
        drainTask = sessionManager.scheduleAccountJob(() -> internalProcess(ticket), Duration.ofNanos(delay));
        if (drainTask == null) {
            for (Intent intent : List.copyOf(intents.values())) {
                finish(intent, MutationOutcome.CANCELLED);
            }
        }
    }

    private void internalProcess(long ticket) {
        synchronized (this) {
            if (ticket != drainTicket || isCancelled()) {
                return;
            }
            drainTask = null;
            draining = true;
        }
        try {
            while (!isCancelled()) {
                Intent next = null;
                long batchSequence;
                synchronized (this) {
                    long now = sessionManager.nanoTime();
                    for (Intent intent : intents.values()) {
                        if (!intent.requester.isStopped() && !intent.checking && readyIn(intent, now) == 0) {
                            next = intent;
                            break;
                        }
                    }
                    if (next == null) {
                        if (!pollRequested || remaining(pollRetryAt, now) > 0) {
                            return;
                        }
                        pollRequested = false;
                    }
                    batchSequence = intentSequence;
                }
                if (next == null) {
                    pollFriendRequests();
                } else {
                    processIntent(next, batchSequence);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                draining = false;
                callInternalProcess();
            }
        }
    }

    private long readyIn(Intent intent, long now) {
        Operation lane = intent.restricted ? Operation.REMOVE : intent.operation;
        return Math.max(remaining(limits.get(lane), now), remaining(intent.retryAt, now));
    }

    private static long remaining(Long deadline, long now) {
        return deadline == null ? 0 : Math.max(0, deadline - now);
    }

    private synchronized boolean isCurrent(Intent intent) {
        return !isCancelled() && !intent.requester.isStopped() && intents.get(intent.target.xuid()) == intent;
    }

    private void processIntent(Intent intent, long batchSequence) throws InterruptedException {
        Target target = intent.target;
        boolean add = intent.operation == Operation.ADD;
        boolean dispatched = false;
        try {
            if (intent.restricted) {
                handleRestriction(intent);
                return;
            }
            HttpRequest.Builder request = peopleRequest(URI.create(Constants.FRIEND.formatted(target.xuid())), null);
            HttpRequest mutation = (add ? request.PUT(HttpRequest.BodyPublishers.noBody()) : request.DELETE()).build();
            Instant manualActivity = !add && intent.expiryCheck == null ? manualRemovalActivity(target) : null;
            CompletableFuture<HttpResponse<String>> expiryResponse = null;
            synchronized (this) {
                if (!isCurrent(intent)) {
                    return;
                }
                if (intent.expiryCheck != null) {
                    // Admit the request while activity writes are excluded, then release the lock before waiting on Xbox.
                    synchronized (sessionManager.storageManager().playerHistory()) {
                        if (!intent.expiryCheck.stillExpired()) {
                            finish(intent, MutationOutcome.SUPERSEDED);
                            return;
                        }
                        checkRunning();
                        mutationVersion++;
                        dispatched = true;
                        expiryResponse = sendRequestAsync(mutation);
                    }
                } else {
                    mutationVersion++;
                    dispatched = true;
                }
            }
            HttpResponse<String> response = expiryResponse == null ? send(mutation) : awaitExpiryResponse(expiryResponse);
            int status = response.statusCode();
            if (add && status == 200) {
                JsonObject result = responseObject(response.body());
                validateTarget(result, target.xuid());
                boolean friend = requiredBoolean(result, "isFriend");
                if (!friend && !requiredBoolean(result, "friendRequestSent")) {
                    throw new JsonParseException("Xbox did not confirm sending a friend request");
                }
                if (finishSuccess(intent, friend)) {
                    if (friend) {
                        logger.info("Added " + target + " as a friend");
                        if (!intent.requester.isStopped()) {
                            sendInvite(target.xuid());
                        }
                    } else {
                        logger.info("Sent a friend request to " + target);
                    }
                }
            } else if (!add && (status == 200 || status == 204)) {
                if (finishSuccess(intent, false)) {
                    logger.info("Removed " + target + " as a friend"
                        + (intent.expiryCheck == null ? "" : " due to inactivity"));
                    if (intent.expiryCheck == null && manualActivity != null) {
                        sessionManager.onManualFriendRemoved(target.xuid(), manualActivity);
                    }
                }
            } else {
                processFailure(intent, batchSequence, response);
            }
        } catch (IOException | JsonParseException e) {
            retryIntent(intent, false, Duration.ZERO, e instanceof IOException ? "I/O failure" : "invalid success response");
        } catch (AuthenticationException e) {
            if (terminalAuth(e)) {
                finishFailure(intent, e.getMessage(), true);
            } else {
                retryIntent(intent, false, Duration.ofSeconds(15), "authentication unavailable");
            }
        } catch (InterruptedException e) {
            synchronized (this) {
                finish(intent, MutationOutcome.CANCELLED);
            }
            throw e;
        } finally {
            if (dispatched) {
                synchronized (this) {
                    mutationVersion++;
                }
            }
        }
    }

    private synchronized boolean finishSuccess(Intent intent, boolean friend) {
        if (!isCurrent(intent)) {
            return false;
        }
        Target target = intent.target;
        if (intent.operation == Operation.REMOVE || friend) {
            mutationVersion++;
            updateCache(target, friend);
        }
        if (intent.operation == Operation.ADD && friend) {
            recordFriendAdded(target);
        }
        finish(intent, MutationOutcome.APPLIED);
        return true;
    }

    private void updateCache(Target target, boolean friend) {
        if (lastFriendCache == null) {
            return;
        }
        List<JsonObject> snapshot = new ArrayList<>(lastFriendCache);
        if (!friend) {
            snapshot.removeIf(row -> target.xuid().equals(XboxResponse.string(row.get("xuid"))));
        } else if (snapshot.stream().noneMatch(row -> target.xuid().equals(XboxResponse.string(row.get("xuid"))))) {
            JsonObject row = new JsonObject();
            row.addProperty("xuid", target.xuid());
            row.addProperty("gamertag", target.gamertag());
            row.addProperty("isFriend", true);
            snapshot.add(row);
        }
        lastFriendCache = List.copyOf(snapshot);
    }

    private void recordFriendAdded(Target target) {
        try {
            sessionManager.storageManager().playerHistory().lastSeen(target.xuid(), Instant.now());
        } catch (IOException e) {
            logger.error("Failed to update player history for " + target, e);
        }
    }

    private Instant manualRemovalActivity(Target target) {
        try {
            return sessionManager.storageManager().playerHistory().lastSeen(target.xuid());
        } catch (IOException e) {
            logger.error("Failed to read player history for " + target, e);
            return null;
        }
    }

    private void processFailure(Intent intent, long batchSequence, HttpResponse<String> response) throws InterruptedException {
        int status = response.statusCode();
        long code = errorCode(response.body());
        if (transientStatus(status) || code == 1039) {
            retryIntent(intent, status == 429, retryAfter(response), "HTTP " + status);
        } else if (intent.operation == Operation.ADD && code == 1028) {
            synchronized (this) {
                if (isCurrent(intent)) {
                    logger.error("Friend list full, unable to add " + intent.target + " as a friend");
                    for (Intent queued : List.copyOf(intents.values())) {
                        if (queued.operation == Operation.ADD && !queued.checking && !queued.restricted
                            && queued.sequence <= batchSequence) {
                            finish(queued, MutationOutcome.FAILED);
                        }
                    }
                }
            }
        } else if (intent.operation == Operation.ADD && (code == 1011 || code == 1049)) {
            synchronized (this) {
                if (isCurrent(intent)) {
                    intent.restricted = true;
                    intent.retryAt = null;
                }
            }
        } else {
            finishFailure(intent, "HTTP " + status + (code < 0 ? "" : ", People code " + code), true);
        }
    }

    private void handleRestriction(Intent intent) throws InterruptedException {
        if (!isCurrent(intent)) {
            return;
        }
        Target target = intent.target;
        try {
            HttpRequest request = peopleRequest(URI.create(Constants.FRIEND.formatted(target.xuid())), null).DELETE().build();
            if (!isCurrent(intent)) {
                return;
            }
            HttpResponse<String> response = send(request);
            int status = response.statusCode();
            if (status == 429) {
                synchronized (this) {
                    applyLimit(Operation.REMOVE, sessionManager.nanoTime(), retryDelay(1, retryAfter(response)));
                }
            }
            if (status != 200 && status != 204) {
                logger.debug("Failed to decline friend request from " + target + ": HTTP " + status);
            }
        } catch (IOException | AuthenticationException e) {
            logger.debug("Failed to decline friend request from " + target);
        }
        if (finishFailure(intent, "Xbox account restrictions", true)) {
            var notifications = sessionManager.notificationManager();
            if (notifications != null && !isCancelled() && !intent.requester.isStopped()) {
                try {
                    notifications.sendFriendRestrictionNotification(target.gamertag(), target.xuid());
                } catch (RuntimeException e) {
                    logger.warn("Could not send the friend restriction notification.");
                }
            }
        }
    }

    private synchronized boolean finishFailure(Intent intent, String reason, boolean terminal) {
        if (!isCurrent(intent)) {
            return false;
        }
        finish(intent, MutationOutcome.FAILED);
        if (terminal) {
            suppressRequest(intent);
        }
        logger.warn("Failed to " + intent.operation.name().toLowerCase(Locale.ROOT)
            + " friend " + intent.target + ": " + reason);
        return true;
    }

    private synchronized void retryIntent(Intent intent, boolean rateLimited, Duration hint, String reason) {
        if (isCancelled()) {
            return;
        }
        long now = sessionManager.nanoTime();
        long delay = retryDelay(intent.failures + 1, hint);
        if (rateLimited) {
            applyLimit(intent.operation, now, delay);
        }
        if (isCurrent(intent)) {
            if (++intent.failures >= MAX_ATTEMPTS) {
                if (autoFriend && intent.operation == Operation.ADD) {
                    // A fresh poll may admit another batch after the final backoff expires.
                    pendingAddCooldowns.put(intent.target.xuid(), now + delay);
                }
                finishFailure(intent, reason + " after " + MAX_ATTEMPTS + " attempts", false);
            } else {
                intent.retryAt = now + delay;
            }
        }
    }

    private void suppressRequest(Intent intent) {
        if (autoFriend && intent.operation == Operation.ADD) {
            suppressedRequests.add(intent.target.xuid());
        }
    }

    private void applyLimit(Operation operation, long now, long delay) {
        if (delay > remaining(limits.get(operation), now)) {
            limits.put(operation, now + delay);
        }
    }

    private void pollFriendRequests() throws InterruptedException {
        try {
            HttpResponse<String> response = send(peopleRequest(Constants.FRIEND_REQUESTS, "7").GET().build());
            if (response.statusCode() != 200) {
                failPoll("HTTP " + response.statusCode(), transientStatus(response.statusCode()), retryAfter(response));
                return;
            }
            List<JsonObject> rows = peopleRows(response.body());
            synchronized (this) {
                if (!autoFriend || isCancelled()) {
                    return;
                }
                pollFailures = 0;
                pollRetryAt = null;
                long now = sessionManager.nanoTime();
                pendingAddCooldowns.values().removeIf(deadline -> remaining(deadline, now) == 0);
                Set<String> pending = new HashSet<>();
                for (JsonObject row : rows) {
                    String xuid = XboxResponse.string(row.get("xuid"));
                    if (((Long.parseUnsignedLong(xuid) >>> 52) == 1) || !pending.add(xuid)) {
                        continue;
                    }
                    if (!suppressedRequests.contains(xuid) && !pendingAddCooldowns.containsKey(xuid)
                        && !intents.containsKey(xuid)) {
                        String gamertag = XboxResponse.string(row.get("gamertag"));
                        Target target = new Target(xuid, gamertag == null ? "Unknown" : gamertag);
                        intents.put(xuid, new Intent(target, Operation.ADD, sessionManager, ++intentSequence));
                    }
                }
                suppressedRequests.retainAll(pending);
            }
        } catch (IOException | JsonParseException e) {
            failPoll("unavailable People response", true, Duration.ZERO);
        } catch (AuthenticationException e) {
            failPoll(e.getMessage(), !terminalAuth(e), Duration.ofSeconds(15));
        }
    }

    private synchronized void failPoll(String reason, boolean retry, Duration hint) {
        if (isCancelled()) {
            return;
        }
        if (retry) {
            pollRetryAt = sessionManager.nanoTime() + retryDelay(++pollFailures, hint);
            if (pollFailures < MAX_ATTEMPTS) {
                pollRequested = true;
                return;
            }
        }
        pollRequested = false;
        pollFailures = 0;
        logger.warn("Failed to check pending Xbox friend requests: " + reason);
    }

    private static boolean terminalAuth(AuthenticationException e) {
        return e instanceof AgeVerificationException || e instanceof AuthenticationCancelledException;
    }

    private static boolean transientStatus(int status) {
        return status == 408 || status == 429 || status >= 500 && status <= 599;
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        return SessionRateLimitException.parseRetryAfter(response.headers().firstValue("Retry-After").orElse(null), Instant.now());
    }

    private static long retryDelay(int failures, Duration hint) {
        Duration backoff = Duration.ofSeconds(1L << (failures - 1));
        return SessionManagerCore.delayNanos(hint.compareTo(backoff) > 0 ? hint : backoff);
    }

    private static long errorCode(String body) {
        try {
            FriendModifyResponse response = Constants.GSON.fromJson(responseObject(body), FriendModifyResponse.class);
            return response.code() > 0 ? response.code() : -1;
        } catch (JsonParseException e) {
            return -1;
        }
    }

    private static JsonObject responseObject(String body) {
        JsonObject object = XboxResponse.object(XboxResponse.JSON.fromJson(body, JsonElement.class));
        if (object == null) {
            throw new JsonParseException("Expected a People object");
        }
        return object;
    }

    private static List<JsonObject> peopleRows(String body) {
        JsonElement people = responseObject(body).get("people");
        if (people == null || !people.isJsonArray()) {
            throw new JsonParseException("Missing People list");
        }
        List<JsonObject> rows = new ArrayList<>();
        for (JsonElement element : people.getAsJsonArray()) {
            JsonObject row = XboxResponse.object(element);
            String xuid = row == null ? null : XboxResponse.string(row.get("xuid"));
            if (!XboxResponse.isXuid(xuid)) {
                throw new JsonParseException("Invalid People list entry");
            }
            JsonElement gamertag = row.get("gamertag");
            if (gamertag != null && !gamertag.isJsonNull() && XboxResponse.string(gamertag) == null) {
                throw new JsonParseException("Invalid People field gamertag");
            }
            if (row.has("isFriend") && !row.get("isFriend").isJsonNull()) {
                requiredBoolean(row, "isFriend");
            }
            rows.add(row);
        }
        return List.copyOf(rows);
    }

    private static List<PeopleResponse.Person> decodePeople(List<JsonObject> rows) {
        return rows.stream().map(row -> Constants.GSON.fromJson(row, PeopleResponse.Person.class)).toList();
    }

    private static void validateTarget(JsonObject response, String xuid) {
        if (response.has("xuid") && !xuid.equals(XboxResponse.string(response.get("xuid")))) {
            throw new JsonParseException("Xbox returned another user's relationship");
        }
    }

    private static boolean requiredBoolean(JsonObject response, String name) {
        JsonElement value = response.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new JsonParseException("Invalid People field " + name);
        }
        return value.getAsBoolean();
    }

    private static void requireReadSuccess(HttpResponse<?> response) throws XboxFriendsException {
        if (response.statusCode() != 200) {
            throw new XboxFriendsException("Xbox People read failed with HTTP " + response.statusCode());
        }
    }

    private HttpRequest.Builder peopleRequest(URI uri, String contract) throws InterruptedException {
        checkRunning();
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
            .header("Authorization", sessionManager.getTokenHeader())
            .timeout(REQUEST_TIMEOUT);
        if (contract != null) {
            request.header("x-xbl-contract-version", contract).header("accept-language", "en-GB");
        }
        return request;
    }

    /** Send the configured initial invite to a newly accepted friend. */
    public void sendInvite(String xuid) {
        if (!initialInvite || isCancelled()) {
            return;
        }
        try {
            CreateHandleRequest handle = new CreateHandleRequest(1, "invite",
                new SessionRef(Constants.SERVICE_CONFIG_ID, Constants.TEMPLATE_NAME, sessionManager.getSessionId()),
                xuid, Map.of("titleId", Constants.TITLE_ID));
            HttpRequest request = peopleRequest(Constants.CREATE_HANDLE, null)
                .header("x-xbl-contract-version", "107")
                .POST(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(handle)))
                .build();
            int status = send(request).statusCode();
            if (status < 200 || status >= 300) {
                logger.warn("Failed to send initial Xbox invite to " + xuid + ": HTTP " + status);
            }
        } catch (IOException | InterruptedException | AuthenticationException e) {
            if (!isCancelled()) {
                logger.error("Failed to send initial Xbox invite to " + xuid, e);
            }
        }
    }

    private boolean isCancelled() {
        return sessionManager.isStopped() || Thread.currentThread().isInterrupted();
    }

    private void checkRunning() throws InterruptedException {
        if (isCancelled()) {
            throw new InterruptedException("Account stopped");
        }
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        checkRunning();
        HttpResponse<String> response;
        try {
            response = sendRequest(request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        checkRunning();
        return response;
    }

    HttpResponse<String> sendRequest(HttpRequest request) throws IOException, InterruptedException {
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    CompletableFuture<HttpResponse<String>> sendRequestAsync(HttpRequest request) {
        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> awaitExpiryResponse(CompletableFuture<HttpResponse<String>> request)
            throws IOException, InterruptedException {
        try {
            HttpResponse<String> response = request.get();
            checkRunning();
            return response;
        } catch (ExecutionException e) {
            throw new IOException("Expiry request failed", e.getCause());
        } catch (CancellationException e) {
            throw new IOException("Expiry request was cancelled", e);
        } catch (InterruptedException e) {
            request.cancel(true);
            throw e;
        }
    }
}
