package com.rtm516.mcxboxbroadcast.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
    void rejectsRedirectResponsesAndUnknownGalleryImageHosts() throws IOException {
        Path screenshot = screenshot();
        respond(302, "");
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET"), methods());

        list(item("outside", true).replace("persona.franchise.minecraft-services.net", "cdn.invalid"));
        assertFalse(gallery.setShowcase(screenshot.toFile()));
        assertEquals(List.of("GET", "GET"), methods());
        assertEquals("test-token", requests.getFirst().headers().firstValue("Authorization").orElseThrow());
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

    private static final class QuietLogger implements Logger {
        @Override public void info(String message) {}
        @Override public void warn(String message) {}
        @Override public void error(String message) {}
        @Override public void error(String message, Throwable failure) {}
        @Override public void debug(String message) {}
        @Override public Logger prefixed(String prefix) { return this; }
    }
}
