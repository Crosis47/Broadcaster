package com.rtm516.mcxboxbroadcast.core.notifications;

import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;

import java.util.IllegalFormatException;

public class BaseNotificationManager implements NotificationManager {
    protected final Logger logger;
    protected final CoreConfig.NotificationConfig config;

    public BaseNotificationManager(Logger logger, CoreConfig.NotificationConfig config) {
        this.logger = logger;
        this.config = config;
    }

    /**
     * Sends the notification for when the session is expired and needs to be updated
     *
     * @param verificationUri The verification URI to use
     * @param userCode The user code to use
     */
    public void sendSessionExpiredNotification(String verificationUri, String userCode) {
        if (isEnabled()) {
            sendFormatted(config.sessionExpiredMessage(), verificationUri, userCode);
        }
    }

    /**
     * Sends the notification for when a friend has restrictions in place that prevent them from be friend with our account
     *
     * @param username The username of the user
     * @param xuid The XUID of the user
     */
    public void sendFriendRestrictionNotification(String username, String xuid) {
        if (isEnabled()) {
            sendFormatted(config.friendRestrictionMessage(), username, xuid);
        }
    }

    protected final boolean isEnabled() {
        return config != null && config.enabled();
    }

    private void sendFormatted(String template, String first, String second) {
        String message;
        try {
            message = template.formatted(first, second);
        } catch (IllegalFormatException | NullPointerException e) {
            logger.warn("Could not format a webhook notification. Check its configured template.");
            return;
        }
        sendNotification(message);
    }

    protected void sendNotification(String message) {
    }
}
