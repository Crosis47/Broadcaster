package com.rtm516.mcxboxbroadcast.core;

import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationCancelledException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.ping.PingUtil;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import io.netty.handler.timeout.ReadTimeoutException;
import net.lenni0451.commons.httpclient.exceptions.HttpRequestException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.file.FileSystemException;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Owns platform startup and metadata updates until the manager hands transport recovery to core. */
public final class BroadcastLifecycle {
    private final CoreConfig config;
    private final Logger logger;
    private final Supplier<SessionManager> managers;
    private final InetSocketAddress target;
    private final Consumer<Generation> startup;
    private final Consumer<Generation> refresh;
    private final boolean reportWrites;
    private volatile Generation current;
    private SessionInfo lastDetails;
    private boolean stopped;

    public BroadcastLifecycle(CoreConfig config, Logger logger, Supplier<SessionManager> managers, SessionInfo defaults,
                              Consumer<Generation> startup, Consumer<Generation> refresh, boolean reportWrites) {
        this.config = config;
        this.logger = logger;
        this.managers = managers;
        this.lastDetails = defaults.copy();
        this.target = PingUtil.signalingAddress(defaults.getIp(), defaults.getPort());
        this.startup = startup;
        this.refresh = refresh;
        this.reportWrites = reportWrites;
    }

    /** Transfers storage ownership to the new manager, or closes it if construction fails. */
    public static SessionManager createManager(StorageManager storage, NotificationManager notifications, Logger logger) {
        try {
            return new SessionManager(storage, notifications, logger);
        } catch (RuntimeException | Error failure) {
            try {
                storage.close();
            } catch (IOException | RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    public Generation current() {
        return current;
    }

    /** Returns whether a new generation was configured and its startup scheduled. */
    public boolean restart() {
        return restart(null);
    }

    private synchronized boolean restart(Generation expected) {
        if (stopped || (expected != null && (expected != current || !expected.active))) {
            return false;
        }
        if (current != null) {
            Generation previous = current;
            current = null;
            previous.close(true);
            lastDetails = previous.snapshot();
        }
        SessionManager manager = null;
        try {
            manager = managers.get();
            manager.setSessionConfig(config.session());
            Generation next = new Generation(manager, lastDetails);
            manager.restartCallback(() -> restart(next));
            current = next;
            next.schedule(() -> createSession(next, 0), Duration.ZERO);
            return true;
        } catch (RuntimeException failure) {
            Generation failed = current;
            current = null;
            try {
                if (failed != null) {
                    failed.close(true);
                } else if (manager != null) {
                    manager.shutdown();
                }
            } catch (RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            String reason = failure.getMessage();
            logger.error("Failed to set up MCXboxBroadcast. "
                + (reason == null || reason.isBlank() ? failure.getClass().getSimpleName() : reason));
            logger.debug(logger.getStackTrace(failure));
            return false;
        }
    }

    public synchronized void stop() {
        stopped = true;
        if (current != null) {
            current.close(true);
            current = null;
        }
    }

    private void createSession(Generation generation, int attempts) {
        if (!generation.active) {
            return;
        }
        SessionManager manager = generation.manager;
        try {
            if (attempts == 0) {
                generation.ifActive(() -> manager.logger().info(
                    "Using NetherNet HTTP(S) signaling at " + PingUtil.endpointAddress(target)));
                startup.accept(generation);
                refresh.accept(generation);
            }
            if (!generation.active) {
                return;
            }
            if (manager.init(generation.snapshot(), config.friendSync())) {
                generation.startUpdates();
            } else {
                generation.close(false);
            }
        } catch (SessionCreationException | SessionUpdateException | RuntimeException failure) {
            if (!generation.active) {
                return;
            }
            if (!Thread.currentThread().isInterrupted() && retryable(failure)) {
                int retry = Math.min(attempts + 1, 6);
                Duration delay = SessionManagerCore.recoveryDelay(retry);
                Duration cooldown = manager.sessionRetryDelay(failure);
                Duration wait = delay.compareTo(cooldown) < 0 ? cooldown : delay;
                generation.ifActive(() -> manager.logger().warn("Xbox session startup failed (" + startupFailureReason(failure)
                    + "). Retrying in " + SessionManagerCore.retrySeconds(wait) + " seconds."));
                generation.schedule(() -> createSession(generation, retry), wait);
                return;
            }
            generation.ifActive(() -> {
                manager.logger().error("Xbox session startup stopped. " + startupFailureReason(failure)
                    + " Use restart to try again.");
            });
            generation.close(false);
        }
    }

    private void tick(Generation generation) {
        if (!generation.active) {
            return;
        }
        Logger logger = generation.manager.logger();
        try {
            refresh.accept(generation);
            if (generation.active && generation.manager.tryUpdateSession(generation.snapshot()) && reportWrites) {
                generation.ifActive(() -> {
                    if (config.suppressSessionUpdateMessage()) {
                        logger.debug("Updated session!");
                    } else {
                        logger.info("Updated session!");
                    }
                });
            }
        } catch (SessionUpdateException e) {
            generation.ifActive(() -> {
                if (e.getCause() instanceof HttpTimeoutException) {
                    logger.warn("Xbox session update timed out. The next scheduled update will retry.");
                    logger.debug(logger.getStackTrace(e));
                } else {
                    logger.error("Failed to update session information!", e);
                }
            });
        }
    }

    private static String startupFailureReason(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AuthenticationException auth) {
                return auth.getMessage();
            }
        }
        return failure instanceof RuntimeException || failure.getMessage() == null
            ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    private static boolean retryable(Throwable failure) {
        boolean transport = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AuthenticationCancelledException || cause instanceof AgeVerificationException
                || cause instanceof AuthManager.CacheAccessException
                || cause instanceof InterruptedException || cause instanceof FileSystemException) {
                return false;
            }
            if (cause instanceof SessionRateLimitException) {
                return true;
            }
            if (cause instanceof XboxResponse.StatusException response) {
                return transientStatus(response.status());
            }
            if (cause instanceof HttpRequestException response) {
                return transientStatus(response.getResponse().getStatusCode());
            }
            if (cause instanceof WebSocketClientHandshakeException handshake && handshake.response() != null) {
                return transientStatus(handshake.response().status().code());
            }
            transport |= cause instanceof IOException || cause instanceof TimeoutException || cause instanceof ReadTimeoutException;
        }
        return transport;
    }

    private static boolean transientStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status <= 599);
    }

    public final class Generation {
        private final SessionManager manager;
        private final ReentrantLock closeLock = new ReentrantLock();
        private SessionInfo details;
        private ScheduledFuture<?> task;
        private CompletableFuture<?> probe;
        private volatile boolean active = true;
        private volatile boolean ready;

        private Generation(SessionManager manager, SessionInfo details) {
            this.manager = manager;
            this.details = details.copy();
        }

        public Logger logger() {
            return manager.logger();
        }

        public SessionManager readyManager() {
            return active && ready ? manager : null;
        }

        public InetSocketAddress target() {
            return target;
        }

        private synchronized SessionInfo snapshot() {
            return details.copy();
        }

        public synchronized void updateDetails(Consumer<SessionInfo> update) {
            if (active) {
                SessionInfo snapshot = details.copy();
                update.accept(snapshot);
                details = snapshot;
            }
        }

        public synchronized void ifActive(Runnable action) {
            if (active) {
                action.run();
            }
        }

        public synchronized <T> CompletableFuture<T> probe(Supplier<CompletableFuture<T>> start) {
            if (!active) {
                return CompletableFuture.failedFuture(new CancellationException());
            }
            CompletableFuture<T> result = start.get();
            probe = result;
            return result;
        }

        private synchronized void schedule(Runnable work, Duration delay) {
            if (active) {
                task = manager.scheduledThread().schedule(work, SessionManagerCore.delayNanos(delay), TimeUnit.NANOSECONDS);
            }
        }

        private synchronized void startUpdates() {
            if (active) {
                int interval = config.session().updateInterval();
                task = manager.scheduledThread().scheduleWithFixedDelay(() -> tick(this), interval, interval, TimeUnit.SECONDS);
                ready = true;
            }
        }

        private void close(boolean interrupt) {
            if (interrupt) {
                closeLock.lock();
            } else if (!closeLock.tryLock()) {
                // The external stop is already waiting for this startup worker to return.
                return;
            }
            try {
                synchronized (this) {
                    if (active) {
                        active = false;
                        if (task != null) {
                            task.cancel(interrupt);
                        }
                        if (probe != null) {
                            probe.cancel(true);
                        }
                    }
                }
                manager.shutdown();
            } finally {
                closeLock.unlock();
            }
        }
    }
}
