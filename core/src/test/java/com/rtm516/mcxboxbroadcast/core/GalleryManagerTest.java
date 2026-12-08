package com.rtm516.mcxboxbroadcast.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;

class GalleryManagerTest {
    @TempDir Path temp;
    private final List<HttpRequest> requests = new ArrayList<>();
    private final Queue<GalleryManager.Response> responses = new ArrayDeque<>();
    private final GalleryManager gallery = new GalleryManager(new QuietLogger(), () -> "123", () -> "test-token",
            (request, limit, deadline) -> {
                requests.add(request);
                assertFalse(responses.isEmpty(), () -> "Unexpected gallery request: " + request.method());
                return responses.remove();
            });

    @Test
    void logsRequestStageAndSafeCauseWithoutRawExceptionDetails() throws IOException {
        var warnings = new ArrayList<String>();
        var logger = new QuietLogger() {
            @Override public void warn(String message) { warnings.add(message); }
        };
        var failing = new GalleryManager(logger, () -> "123", () -> "test-token", (request, limit, deadline) -> {
            if (request.method().equals("GET")) {
                return new GalleryManager.Response(200,
                        "{\"result\":{\"showcasedImages\":[]}}".getBytes(StandardCharsets.UTF_8));
            }
            throw new IOException("sensitive URL", new UnresolvedAddressException());
        });
        assertFalse(failing.setShowcase(screenshot().toFile()));
        assertEquals(List.of("Showcase image sync could not be confirmed: gallery upload: DNS lookup failed"), warnings);
    }

    @Test
    void galleryTransportDistinguishesMissingHeadersTruncatedBodyAndOversizedBody() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/no-headers", exchange -> exchange.close());
        server.createContext("/truncated", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write("private-body-marker".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/oversized", exchange -> {
            try (exchange) {
                byte[] body = "private-body-marker".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String missing = failureFor(server, "/no-headers", 1024);
            String truncated = failureFor(server, "/truncated", 1024);
            String oversized = failureFor(server, "/oversized", 4);
            assertTrue(missing.startsWith("before response headers: "), missing);
            assertTrue(truncated.startsWith("after HTTP 200 over HTTP/1.1: "), truncated);
            assertTrue(oversized.startsWith("after HTTP 200 over HTTP/1.1: response exceeded the 4-byte limit (received at least "),
                oversized);
            assertFalse((missing + truncated + oversized).contains("private-body-marker"));
            var limitedGallery = new GalleryManager(new QuietLogger(), () -> "123", () -> "test-token",
                (request, limit, deadline) -> {
                    requests.add(request);
                    return GalleryManager.sendBounded(loopbackGet(server, "/oversized"), 4, deadline);
                });
            assertFalse(limitedGallery.setShowcase(screenshot().toFile()));
            assertEquals(List.of("GET"), methods());
        } finally {
            server.stop(0);
        }
    }

    private static String failureFor(HttpServer server, String path, int limit) {
        IOException error = assertThrows(IOException.class,
            () -> GalleryManager.sendBounded(loopbackGet(server, path), limit, System.nanoTime() + Duration.ofSeconds(4).toNanos()));
        return GalleryManager.describeRequestFailure(error);
    }

    private static HttpRequest loopbackGet(HttpServer server, String path) {
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
        return HttpRequest.newBuilder(uri).GET().build();
    }

    @Test
    void readsGalleryAboveOldByteLimitAndKeepsAnExistingFeaturedMatch() throws IOException {
        Path screenshot = screenshot();
        byte[] image = Files.readAllBytes(screenshot);
        byte[] list = ("{\"result\":{\"showcasedImages\":[" + item("match", true) + "]},\"metadata\":\""
            + "x".repeat(300 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/list", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, list.length);
                exchange.getResponseBody().write(list);
            }
        });
        server.start();
        try {
            var largeGallery = new GalleryManager(new QuietLogger(), () -> "123", () -> "test-token",
                (request, limit, deadline) -> {
                    requests.add(request);
                    if (request.uri().getPath().endsWith("/xuid/123")) {
                        return GalleryManager.sendBounded(loopbackGet(server, "/list"), limit, deadline);
                    }
                    assertTrue(request.uri().getPath().endsWith("/image/match"));
                    assertEquals(4 * 1024 * 1024, limit);
                    return new GalleryManager.Response(200, image);
                });
            assertTrue(largeGallery.setShowcase(screenshot.toFile()));
            assertEquals(List.of("GET", "GET"), methods());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void findsFeaturedMatchAndRechecksOnlyTheListOnRepeat() throws IOException {
        Path screenshot = screenshot();
        list(item("other", true), item("match", true), item("untouched", false));
        responses.add(new GalleryManager.Response(200, image(0xFFFF0000, "png")));
        responses.add(new GalleryManager.Response(200, image(0xFF000000, "gif")));

        assertTrue(gallery.setShowcase(screenshot.toFile()));
        assertEquals(3, requests.size());
        list(item("match", true), item("other", true));
        assertTrue(gallery.setShowcase(screenshot.toFile()));
        assertEquals(4, requests.size());
        assertTrue(requests.stream().allMatch(request -> request.method().equals("GET")));
        assertTrue(responses.isEmpty());
    }

    @Test
    void leavesAnUnfeaturedMatchAndOtherMediaAlone() throws IOException {
        Path screenshot = screenshot();
        list(item("unfeatured", false), item("other", false));
        responses.add(new GalleryManager.Response(200, image(0xFF000000, "gif")));
        responses.add(new GalleryManager.Response(200, image(0xFFFF0000, "png")));
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET", "GET"), methods());
    }

    @Test
    void uploadsWithExistingFeaturedHeaderAndRequiresConfirmation() throws IOException {
        Path screenshot = screenshot();
        list(item("other", true));
        responses.add(new GalleryManager.Response(200, image(0xFFFF0000, "png")));
        respond(202, "{\"result\":" + item("upload", true) + "}");
        assertTrue(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET", "POST"), methods());
        assertEquals("true", requests.getLast().headers().firstValue("x-ms-showcased-featured").orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"result\":{\"id\":\"upload\",\"isFeatured\":false}}", "{"})
    void ambiguousAcceptedUploadDoesNotRetryOrDelete(String response) throws IOException {
        list();
        respond(202, response);
        assertFalse(gallery.setShowcase(screenshot().toFile()));
        assertEquals(List.of("GET", "POST"), methods());
    }

    @Test
    void failedUploadAndInvalidImagesLeaveGalleryIntact() throws IOException {
        Path screenshot = screenshot();
        list();
        respond(503, "{}");
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "POST"), methods());

        list(item("other", true));
        respond(200, "invalid image");
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "POST", "GET", "GET"), methods());

        list();
        Files.writeString(screenshot, "invalid screenshot");
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "POST", "GET", "GET", "GET"), methods());
    }

    @Test
    void retriesTransientReadsOnceAndRejectsInvalidList() throws IOException {
        respond(503, "{}");
        respond(200, "{\"result\":null}");
        assertFalse(gallery.setShowcase(screenshot().toFile()));
        assertEquals(List.of("GET", "GET"), methods());
    }

    @Test
    void rejectsMissingFeatureStatusAndOversizedImageDimensions() throws IOException {
        Path screenshot = screenshot();
        list(item("unknown", true).replace("\"isFeatured\":true,", ""));
        assertFalse(gallery.setShowcase(screenshot.toFile()));

        list(item("oversized", true));
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(4097, 1, BufferedImage.TYPE_INT_RGB), "png", bytes));
        responses.add(new GalleryManager.Response(200, bytes.toByteArray()));
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET", "GET"), methods());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://persona.franchise.minecraft-services.net/img",
            "https://persona.franchise.minecraft-services.net.other.invalid/img",
            "https://persona.franchise.minecraft-services.net:8443/img",
            "https://user@persona.franchise.minecraft-services.net/img", "https://other.invalid/img", "/img"})
    void rejectsUnapprovedCredentialDestinationsBeforeSending(String uri) {
        assertThrows(IOException.class, () -> GalleryManager.request(URI.create(uri), "test-token"));
    }

    @Test
    void rejectsGalleryAndImageRedirects() throws IOException {
        Path screenshot = screenshot();
        respond(302, "");
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET"), methods());

        list(item("outside", true).replace("persona.franchise.minecraft-services.net", "cdn.gatherings.franchise.minecraft-services.net"));
        respond(302, "");
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET", "GET"), methods());
        assertTrue(requests.getLast().headers().firstValue("Authorization").isEmpty());
    }

    @Test
    void fetchesApprovedCdnImageWithoutForwardingAuthorization() throws IOException {
        Path screenshot = screenshot();
        String asset = "https://cdn.gatherings.franchise.minecraft-services.net/public/image/match?signature=opaque%2Bvalue";
        list(item("match", true).replace("https://persona.franchise.minecraft-services.net/image/match", asset));
        responses.add(new GalleryManager.Response(200, Files.readAllBytes(screenshot)));

        assertTrue(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET"), methods());
        assertEquals("test-token", requests.getFirst().headers().firstValue("Authorization").orElseThrow());
        assertEquals(URI.create(asset), requests.getLast().uri());
        assertTrue(requests.getLast().headers().firstValue("Authorization").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"persona.franchise.minecraft-services.net", "persona-secondary.franchise.minecraft-services.net"})
    void authenticatesImageDownloadsFromMinecraftPersonaHosts(String host) throws IOException {
        Path screenshot = screenshot();
        String asset = "https://" + host + "/image/match";
        list(item("match", true).replace("https://persona.franchise.minecraft-services.net/image/match", asset));
        responses.add(new GalleryManager.Response(200, Files.readAllBytes(screenshot)));

        assertTrue(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET"), methods());
        assertEquals(URI.create(asset), requests.getLast().uri());
        assertEquals("test-token", requests.getLast().headers().firstValue("Authorization").orElseThrow());
    }

    @Test
    void skipsAnUnsupportedHostWithoutLoggingTheSignedUrlOrUploading() throws IOException {
        var warnings = new ArrayList<String>();
        var logger = new QuietLogger() {
            @Override public void warn(String message) { warnings.add(message); }
        };
        String host = "persona-secondary.franchise.minecraft-services.net.example.com";
        var unauthorizedGallery = new GalleryManager(logger, () -> "123", () -> "test-token", (request, limit, deadline) -> {
            requests.add(request);
            assertNotEquals(host, request.uri().getHost());
            return responses.remove();
        });
        list(item("match", true).replace("https://persona.franchise.minecraft-services.net/image/match",
            "https://" + host + "/private-path?signature=private-query"));

        assertFalse(unauthorizedGallery.setShowcase(screenshot().toFile()));
        assertEquals(List.of("GET"), methods());
        assertEquals(List.of("Showcase image sync could not be confirmed: Unsupported gallery image host: " + host), warnings);
    }

    @Test
    void skipsUnsupportedItemAndReusesALaterFeaturedMatch() throws IOException {
        Path screenshot = screenshot();
        list(item("outside", true).replace("persona.franchise.minecraft-services.net", "other.example.com"),
            item("match", true));
        responses.add(new GalleryManager.Response(200, Files.readAllBytes(screenshot)));

        assertTrue(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET"), methods());
        assertEquals("/image/match", requests.getLast().uri().getPath());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://persona.franchise.minecraft-services.net/image/match",
            "https://persona.franchise.minecraft-services.net:8443/image/match",
            "https://user@persona.franchise.minecraft-services.net/image/match",
            "https://persona.franchise.minecraft-services.net/image/match#fragment"})
    void rejectsUnsafeImageUrlsFromGallery(String destination) throws IOException {
        list(item("match", true).replace("https://persona.franchise.minecraft-services.net/image/match", destination));
        assertFalse(gallery.setShowcase(screenshot().toFile()));
        assertEquals(List.of("GET"), methods());
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "[::1]", "169.254.169.254", "100.64.0.1",
            "cdn.example.com", "other.franchise.minecraft-services.net"})
    void transportBlocksUnapprovedHostsBeforeConnecting(String host) {
        URI image = URI.create("https://" + host + "/image/match");
        var request = HttpRequest.newBuilder(image).GET().build();
        IOException failure = assertThrows(IOException.class,
            () -> GalleryManager.send(request, 1024, System.nanoTime() + Duration.ofSeconds(4).toNanos()));
        assertEquals("Unsupported gallery image host: " + host, failure.getMessage());
    }

    @Test
    void transportRejectsAuthorizationForTheApprovedCdn() {
        URI image = URI.create("https://cdn.gatherings.franchise.minecraft-services.net/public/image/match");
        var request = HttpRequest.newBuilder(image).header("Authorization", "test-token").GET().build();
        IOException failure = assertThrows(IOException.class,
            () -> GalleryManager.send(request, 1024, System.nanoTime() + Duration.ofSeconds(4).toNanos()));
        assertEquals("Unapproved gallery authorization destination", failure.getMessage());
    }

    private Path screenshot() throws IOException {
        return Files.write(temp.resolve("screenshot.jpg"), image(0xFF000000, "png"));
    }

    private static byte[] image(int color, String format) throws IOException {
        BufferedImage image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, color);
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, bytes));
        return bytes.toByteArray();
    }

    private void list(String... items) {
        respond(200, "{\"result\":{\"showcasedImages\":[" + String.join(",", items) + "]}}");
    }

    private static String item(String id, boolean featured) {
        return "{\"id\":\"" + id + "\",\"url\":\"https://persona.franchise.minecraft-services.net/image/"
                + id + "\",\"isFeatured\":" + featured + ",\"lastModified\":\"2026-12-07T00:00:00Z\"}";
    }

    private void respond(int status, String json) {
        responses.add(new GalleryManager.Response(status, json.getBytes(StandardCharsets.UTF_8)));
    }

    private List<String> methods() {
        return requests.stream().map(HttpRequest::method).toList();
    }

    private static class QuietLogger implements Logger {
        @Override public void info(String message) {}
        @Override public void warn(String message) {}
        @Override public void error(String message) {}
        @Override public void error(String message, Throwable failure) {}
        @Override public void debug(String message) {}
        @Override public Logger prefixed(String prefix) { return this; }
    }
}
