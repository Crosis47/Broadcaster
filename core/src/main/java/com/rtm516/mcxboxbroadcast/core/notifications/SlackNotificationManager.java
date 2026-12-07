package com.rtm516.mcxboxbroadcast.core.notifications;

import com.google.gson.JsonObject;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class SlackNotificationManager extends BaseNotificationManager {
    private final Duration deadline;

    public SlackNotificationManager(Logger logger, CoreConfig.NotificationConfig config) {
        this(logger, config, Duration.ofSeconds(5));
    }

    SlackNotificationManager(Logger logger, CoreConfig.NotificationConfig config, Duration deadline) {
        super(logger, config);
        this.deadline = deadline;
    }

    @Override
    public void sendNotification(String message) {
        if (!isEnabled() || Thread.currentThread().isInterrupted()) {
            return;
        }

        HttpRequest request;
        try {
            JsonObject payload = new JsonObject();
            payload.addProperty("text", message);
            request = HttpRequest.newBuilder(URI.create(config.webhookUrl()))
                    .timeout(deadline)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();
        } catch (IllegalArgumentException | NullPointerException e) {
            logger.warn("Could not build the webhook request. Check the configured webhook URL.");
            return;
        }

        CompletableFuture<HttpResponse<Void>> pending;
        try {
            pending = Client.INSTANCE.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        } catch (RuntimeException e) {
            logger.warn("Could not start the webhook request.");
            return;
        }

        try {
            int status = pending.get(deadline.toNanos(), TimeUnit.NANOSECONDS).statusCode();
            if (status < 200 || status >= 300) {
                logger.warn("Webhook returned HTTP " + status + ".");
            }
        } catch (TimeoutException e) {
            pending.cancel(true);
            logger.warn("Webhook request timed out.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.cancel(true);
        } catch (ExecutionException e) {
            logger.warn(e.getCause() instanceof HttpTimeoutException
                    ? "Webhook request timed out." : "Could not deliver the webhook notification.");
        }
    }

    private static final class Client {
        private static final HttpClient INSTANCE = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }
}
