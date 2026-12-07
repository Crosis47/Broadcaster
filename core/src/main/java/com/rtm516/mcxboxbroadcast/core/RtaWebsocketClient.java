package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.models.ws.MessageType;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.enums.HandshakeState;
import org.java_websocket.exceptions.InvalidHandshakeException;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshake;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;

/**
 * Handle the connection and authentication with the RTA websocket
 */
public class RtaWebsocketClient extends WebSocketClient {
    private static final int CONNECTION_SEQUENCE = 1;
    private static final int FRIENDS_SEQUENCE = 2;
    private final SessionManagerCore sessionManager;

    private volatile String connectionId;
    private long connectionSubscription = -1;
    private long friendsSubscription = -1;
    private final Logger logger;
    private final String xuid;
    private final CompletableFuture<String> connectionIdFuture;
    private volatile boolean retired;

    /**
     * Create a new websocket and add the Authorization header
     *
     * @param sessionManager The session manager this websocket is for
     */
    public RtaWebsocketClient(SessionManagerCore sessionManager) {
        this(sessionManager, sessionManager.getTokenHeader());
    }

    RtaWebsocketClient(SessionManagerCore sessionManager, String authorization) {
        this(sessionManager, authorization, new CompletableFuture<>());
    }

    private RtaWebsocketClient(SessionManagerCore sessionManager, String authorization, CompletableFuture<String> connectionIdFuture) {
        super(Constants.RTA_WEBSOCKET, new RateLimitAwareDraft(connectionIdFuture), null, (int) Constants.WEBSOCKET_CONNECTION_TIMEOUT.toMillis());
        addHeader("Authorization", authorization);
        this.connectionIdFuture = connectionIdFuture;
        this.sessionManager = sessionManager;
        this.xuid = sessionManager.getXuid();
        this.logger = sessionManager.logger();
    }

    /**
     * A helper method to get the stored connection ID
     *
     * @return The stored connection ID
     */
    public String getConnectionId() {
        return connectionId;
    }

    public CompletableFuture<String> getConnectionIdFuture() {
        return connectionIdFuture;
    }

    void retire() {
        retired = true;
        if (isOpen()) {
            close();
        } else if (!isClosed() && !isClosing()) {
            // close() only starts a WebSocket close handshake after the write thread exists.
            Socket socket = getSocket();
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException e) {
                    logger.debug("Failed to close pending RTA socket (" + e.getClass().getSimpleName() + ")");
                }
            }
        }
    }

    /**
     * When the web socket connects send the request for the connection ID
     *
     * @see WebSocketClient#onOpen(ServerHandshake)
     *
     * @param serverHandshake The handshake of the websocket instance
     */
    @Override
    public void onOpen(ServerHandshake serverHandshake) {
        if (retired) {
            close();
        } else {
            send("[1," + CONNECTION_SEQUENCE + ",\"https://sessiondirectory.xboxlive.com/connections/\"]");
        }
    }

    /**
     * When we get a message check if it's a connection ID message
     * and handle otherwise ignore it
     *
     * @see WebSocketClient#onMessage(String)
     *
     * @param message The UTF-8 decoded message that was received.
     */
    @Override
    public void onMessage(String message) {
        if (retired) {
            return;
        }

        JsonArray frame;
        try {
            frame = XboxResponse.JSON.fromJson(message, JsonArray.class);
        } catch (JsonParseException e) {
            logger.debug("Ignoring malformed RTA frame");
            return;
        }
        MessageType type = frame == null || frame.isEmpty()
            ? null : MessageType.fromValue((int) XboxResponse.unsignedInt(frame.get(0)));
        if (type == null) {
            logger.debug("Ignoring RTA frame with an invalid type");
            return;
        }
        switch (type) {
            case Subscribe -> receiveSubscription(frame);
            case Event -> receiveEvent(frame);
            case Resync -> {
                if (frame.size() == 1 && connectionSubscription >= 0) {
                    sessionManager.onRtaSessionChanged(this);
                }
            }
            case Unsubscribe -> {
                // This client never sends an unsubscribe request.
                logger.debug("Ignoring unsolicited RTA unsubscribe response");
            }
        }
    }

    private void receiveSubscription(JsonArray frame) {
        if (frame.size() < 3) {
            return;
        }
        long sequence = XboxResponse.unsignedInt(frame.get(1));
        long status = XboxResponse.unsignedInt(frame.get(2));
        if (sequence != CONNECTION_SEQUENCE && sequence != FRIENDS_SEQUENCE) {
            return;
        }
        if (status != 0) {
            if (status >= 0) {
                logger.debug("RTA subscription returned status " + status + " for sequence " + sequence);
            }
            return;
        }
        if (frame.size() != 5) {
            return;
        }
        long subscription = XboxResponse.unsignedInt(frame.get(3));
        if (subscription < 0) {
            return;
        }
        if (sequence == CONNECTION_SEQUENCE && !connectionIdFuture.isDone() && frame.get(4).isJsonObject()) {
            String id = XboxResponse.string(frame.get(4).getAsJsonObject().get("ConnectionId"));
            if (id != null && id.matches("[!-~]+")) {
                send("[1," + FRIENDS_SEQUENCE + ",\"https://social.xboxlive.com/users/xuid(" + xuid + ")/friends\"]");
                connectionSubscription = subscription;
                connectionId = id;
                connectionIdFuture.complete(id);
                logger.debug("Subscribed to Xbox session notifications");
            }
        } else if (sequence == FRIENDS_SEQUENCE && connectionSubscription >= 0
            && friendsSubscription < 0 && subscription != connectionSubscription) {
            friendsSubscription = subscription;
            logger.debug("Subscribed to Xbox friend notifications");
        }
    }

    private void receiveEvent(JsonArray frame) {
        if (frame.size() != 3 || !frame.get(2).isJsonObject()) {
            return;
        }
        long subscription = XboxResponse.unsignedInt(frame.get(1));
        if (subscription < 0) {
            return;
        }
        JsonObject data = frame.get(2).getAsJsonObject();
        if (subscription == friendsSubscription
            && "IncomingFriendRequestCountChanged".equals(XboxResponse.string(data.get("NotificationType")))) {
            sessionManager.onRtaFriendChanged(this);
        } else if (subscription == connectionSubscription) {
            JsonElement ncid = data.get("ncid");
            JsonElement taps = data.get("shoulderTaps");
            String notificationId = XboxResponse.string(ncid);
            if ((notificationId != null && !notificationId.isBlank()) || XboxResponse.unsignedInt(ncid) >= 0
                || (taps != null && taps.isJsonArray())) {
                sessionManager.onRtaSessionChanged(this);
            }
        }
    }

    /**
     * @see WebSocketClient#onClose(int, String, boolean)
     */
    @Override
    public void onClose(int code, String reason, boolean remote) {
        if (!connectionIdFuture.isDone()) {
            connectionIdFuture.completeExceptionally(new IOException("RTA WebSocket closed before subscription completed (" + code + ")"));
        }

        String reasonString = reason.isEmpty() && code == 1000 ? "Normal close" : reason;
        logger.debug("RTA WebSocket disconnected (" + code + ")");
        if (!retired) {
            sessionManager.onRtaClosed(this, code, reasonString);
        }
    }

    /**
     * @see WebSocketClient#onError(Exception)
     **/
    @Override
    public void onError(Exception ex) {
        if (!retired) {
            if (ex instanceof IOException) {
                logger.debug("RTA WebSocket transport error (" + ex.getClass().getSimpleName() + ")");
            } else {
                logger.error("RTA WebSocket error (" + ex.getClass().getSimpleName() + ")");
            }
        }
    }

    private static final class RateLimitAwareDraft extends Draft_6455 {
        private final CompletableFuture<String> connectionIdFuture;

        private RateLimitAwareDraft(CompletableFuture<String> connectionIdFuture) {
            this.connectionIdFuture = connectionIdFuture;
        }

        @Override
        public Draft copyInstance() {
            return new RateLimitAwareDraft(connectionIdFuture);
        }

        @Override
        public HandshakeState acceptHandshakeAsClient(ClientHandshake request, ServerHandshake response) throws InvalidHandshakeException {
            int status = response.getHttpStatus();
            String retryAfter = response.getFieldValue("Retry-After");
            if (status == 429 || (status == 503 && !retryAfter.isBlank())) {
                connectionIdFuture.completeExceptionally(new SessionRateLimitException("RTA WebSocket upgrade", retryAfter));
                return HandshakeState.NOT_MATCHED;
            }
            if (status != 101) {
                connectionIdFuture.completeExceptionally(new XboxResponse.StatusException(status));
                return HandshakeState.NOT_MATCHED;
            }
            return super.acceptHandshakeAsClient(request, response);
        }
    }
}
