package com.rtm516.mcxboxbroadcast.core;

import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.exceptions.XboxFriendsException;
import com.rtm516.mcxboxbroadcast.core.models.session.JoinSessionRequest;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

/**
 * Simple manager to authenticate and create sessions on Xbox
 */
public class SubSessionManager extends SessionManagerCore {
    private final SessionManager parent;
    private ExpandedSessionInfo.Publication joinedPublication;
    private ExpandedSessionInfo.Publication writtenMembership;
    private ScheduledFuture<?> rejoinTask;
    private boolean refreshShowcase;

    /**
     * Create a new session manager for a sub-session
     *
     * @param id The id of the sub-session
     * @param parent The parent session manager
     * @param storageManager The storage manager to use for storing data
     * @param notificationManager The notification manager to use for sending messages
     * @param logger The logger to use for outputting messages
     */
    public SubSessionManager(String id, SessionManager parent, StorageManager storageManager, NotificationManager notificationManager, Logger logger) {
        super(storageManager, notificationManager, logger.prefixed("Sub-Session " + id));
        this.parent = parent;
    }

    @Override
    public ScheduledExecutorService scheduledThread() {
        return parent.scheduledThread();
    }

    @Override
    void onManualFriendRemoved(String xuid, Instant previousActivity) {
        parent.checkManualRemoval(this, xuid, previousActivity);
    }

    @Override
    public String getSessionId() {
        ExpandedSessionInfo.Publication publication = parent.publication();
        return publication == null ? null : publication.sessionId();
    }

    @Override
    protected boolean handleFriendship() throws SessionCreationException {
        // TODO Some form of force flag just in case the master friends list is full

        try {
            boolean subAdd = friendManager().addIfRequired(parent.getXuid(), parent.getGamertag());
            boolean mainAdd = parent.friendManager().addIfRequired(getXuid(), getGamertag(), this);
            return subAdd || mainAdd;
        } catch (XboxFriendsException e) {
            throw new SessionCreationException("Could not check the parent and child Xbox friendship", e);
        }
    }

    @Override
    protected synchronized void writeSession() throws SessionUpdateException {
        writeSession(parent.publication());
    }

    private void writeSession(ExpandedSessionInfo.Publication target) throws SessionUpdateException {
        if (target == null || target.handleId() == null) {
            throw new SessionUpdateException("Parent Xbox session has no confirmed activity handle");
        }
        updateSessionInternal(Constants.JOIN_SESSION.formatted(target.handleId()),
            new JoinSessionRequest(target.xuid(), target.connectionId()));
    }

    @Override
    protected synchronized void publishSession() throws SessionCreationException, SessionUpdateException {
        ExpandedSessionInfo.Publication target = parent.publication();
        if (target == null || !target.equals(writtenMembership)) {
            writeSession(target);
            writtenMembership = target;
        }
        createActivityHandle(target.sessionId());
        joinedPublication = target;
        writtenMembership = null;
    }

    synchronized void queueParentRejoin() {
        if (isInitialized() && rejoinTask == null && !Objects.equals(parent.publication(), joinedPublication)) {
            rejoinTask = scheduleAccountJob(this::rejoinParent, Duration.ZERO);
        }
    }

    private synchronized void rejoinParent() {
        rejoinTask = null;
        if (!isInitialized() || Objects.equals(parent.publication(), joinedPublication)) {
            return;
        }
        try {
            publishSession();
            if (refreshShowcase) {
                scheduleShowcase();
                refreshShowcase = false;
            }
            queueParentRejoin();
        } catch (SessionCreationException | SessionUpdateException e) {
            if (!isStopped()) {
                logger.warn("Xbox sub-session rejoin pending: " + e.getMessage());
                rejoinTask = scheduleAccountJob(this::rejoinParent, sessionRetryDelay(e));
            }
        }
    }

    @Override
    protected synchronized void refreshSession() {
        if (!isInitialized()) {
            return;
        }
        joinedPublication = null;
        writtenMembership = null;
        refreshShowcase = true;
        queueParentRejoin();
    }
}
