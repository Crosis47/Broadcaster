package com.rtm516.mcxboxbroadcast.core.notifications;

import com.google.gson.JsonParser;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class SlackNotificationManagerTest {
    private static final String WEBHOOK_SECRET = "fixture-webhook-credential";
    private static final String DEVICE_CODE = "fixture-device-code";
    private final RecordingLogger logger = new RecordingLogger();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsSlackCompatibleJsonWithQuotesNewlinesBackslashesAndUnicode() throws Exception {
        var bodies = new LinkedBlockingQueue<String>();
        var contentTypes = new LinkedBlockingQueue<String>();
        String url = serve(exchange -> {
            try (exchange) {
                contentTypes.add(exchange.getRequestHeaders().getFirst("Content-Type"));
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        var notifications = new SlackNotificationManager(logger, new Config(true, url, "Sign in at %s\nCode: %s", "%s (%s)"));
        String name = "Snowman ☃ \"quoted\" \\ backslash\r\n\t";
        notifications.sendSessionExpiredNotification("https://example.invalid/?a=1&b=2", DEVICE_CODE);
        notifications.sendFriendRestrictionNotification(name, "123");

        assertEquals("Sign in at https://example.invalid/?a=1&b=2\nCode: " + DEVICE_CODE, text(bodies));
        assertEquals(name + " (123)", text(bodies));
        assertEquals("application/json", contentTypes.poll(1, TimeUnit.SECONDS));
        assertEquals("application/json", contentTypes.poll(1, TimeUnit.SECONDS));
        assertTrue(logger.warnings.isEmpty());
    }

    @Test
    void disabledNotificationsNeverReadTemplatesOrWebhookUrl() {
        var notifications = new SlackNotificationManager(logger, new CoreConfig.NotificationConfig() {
            @Override public boolean enabled() { return false; }
            @Override public String webhookUrl() { return fail("Disabled URL read"); }
            @Override public String sessionExpiredMessage() { return fail("Disabled sign-in template read"); }
            @Override public String friendRestrictionMessage() { return fail("Disabled friend template read"); }
        });

        notifications.sendSessionExpiredNotification("https://example.invalid", DEVICE_CODE);
        notifications.sendFriendRestrictionNotification("friend", "123");
        notifications.sendNotification("direct notification");
        assertTrue(logger.warnings.isEmpty());
    }

    @Test
    void badTemplatesAndBadUrisProduceRedactedDiagnostics() {
        String badUrl = "https://example.invalid/" + WEBHOOK_SECRET + " with a space";
        var notifications = new SlackNotificationManager(logger, new Config(true, badUrl, "%s %d", "%s (%s)"));

        notifications.sendSessionExpiredNotification("https://example.invalid", DEVICE_CODE);
        notifications.sendFriendRestrictionNotification("friend", "123");

        assertEquals(List.of("Could not format a webhook notification. Check its configured template.",
                "Could not build the webhook request. Check the configured webhook URL."), logger.warnings);
    }

    @Test
    void httpRejectionLogsOnlyTheStatusAndTransportFailuresStayRedacted() throws Exception {
        String url = serve(exchange -> {
            try (exchange) {
                byte[] response = (WEBHOOK_SECRET + " " + DEVICE_CODE).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        var notifications = new SlackNotificationManager(logger, new Config(true, url, "%s %s", "%s (%s)"));

        notifications.sendSessionExpiredNotification("https://example.invalid", DEVICE_CODE);
        stopServer();
        notifications.sendSessionExpiredNotification("https://example.invalid", DEVICE_CODE);

        assertEquals(List.of("Webhook returned HTTP 429.", "Could not deliver the webhook notification."), logger.warnings);
    }

    @Test
    void deadlineAlsoBoundsASlowResponseBody() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        String url = serve(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 10);
                exchange.getResponseBody().write('x');
                exchange.getResponseBody().flush();
                await(release);
            }
        });
        var notifications = new SlackNotificationManager(logger, new Config(true, url, "%s %s", "%s (%s)"),
                Duration.ofMillis(250));

        try {
            assertTimeout(Duration.ofSeconds(3),
                    () -> notifications.sendSessionExpiredNotification("https://example.invalid", DEVICE_CODE));
            assertEquals(List.of("Webhook request timed out."), logger.warnings);
        } finally {
            release.countDown();
        }
    }

    @Test
    void interruptionPreservesTheInterruptAndCancelsTheSend() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String url = serve(exchange -> {
            try (exchange) {
                received.countDown();
                await(release);
            }
        });
        var notifications = new SlackNotificationManager(logger, new Config(true, url, "%s %s", "%s (%s)"));
        FutureTask<Boolean> send = new FutureTask<>(() -> {
            notifications.sendFriendRestrictionNotification("friend", "123");
            return Thread.currentThread().isInterrupted();
        });
        Thread thread = new Thread(send);
        thread.setDaemon(true);
        thread.start();

        try {
            assertTrue(received.await(3, TimeUnit.SECONDS));
            thread.interrupt();
            assertTrue(send.get(3, TimeUnit.SECONDS));
            assertTrue(logger.warnings.isEmpty());
        } finally {
            thread.interrupt();
            release.countDown();
        }
    }

    private String serve(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + WEBHOOK_SECRET + "/slack", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + WEBHOOK_SECRET + "/slack";
    }

    private static String text(LinkedBlockingQueue<String> bodies) throws InterruptedException {
        String body = bodies.poll(1, TimeUnit.SECONDS);
        assertNotNull(body);
        return JsonParser.parseString(body).getAsJsonObject().get("text").getAsString();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Config(boolean enabled, String webhookUrl, String sessionExpiredMessage,
                          String friendRestrictionMessage) implements CoreConfig.NotificationConfig {
    }

    private static final class RecordingLogger implements Logger {
        private final List<String> warnings = new ArrayList<>();

        @Override public void warn(String message) { warnings.add(message); }
        @Override public void error(String message) { fail(message); }
        @Override public void error(String message, Throwable error) { fail(message, error); }
        @Override public void info(String message) { }
        @Override public void debug(String message) { }
        @Override public Logger prefixed(String prefix) { return this; }
    }
}
