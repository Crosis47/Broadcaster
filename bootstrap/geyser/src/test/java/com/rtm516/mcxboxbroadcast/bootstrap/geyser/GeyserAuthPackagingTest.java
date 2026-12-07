package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeyserAuthPackagingTest {
    private static final String AUTH_RESPONSE = "{\"status\":\"ok\"}\n".repeat(64);

    @Test
    void packagedAuthUsesJavaHttpAndDecodesResponsesWithoutExternalClassLookups() throws Exception {
        URL jar = Path.of(System.getProperty("mcxboxbroadcast.extensionJar")).toUri().toURL();
        List<String> missingClasses = new ArrayList<>();

        // Geyser warns when a class is missing locally, before looking in other extensions.
        try (var extension = new URLClassLoader(new URL[]{jar}, ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                try {
                    return super.findClass(name);
                } catch (ClassNotFoundException e) {
                    missingClasses.add(name);
                    throw e;
                }
            }
        }) {
            var factory = extension.loadClass(AuthHttpClientFactory.class.getName());
            Object client = factory.getMethod("createHttpClient").invoke(null);
            assertTrue(client.toString().startsWith("HttpClient#HttpClientExecutor@"));

            var responseType = extension.loadClass("com.rtm516.mcxboxbroadcast.shaded.net.lenni0451.commons.httpclient.HttpResponse");
            var response = responseType.getConstructor(URL.class, int.class, byte[].class, Map.class);
            var decodedContent = responseType.getMethod("getDecodedContent");
            var asString = decodedContent.getReturnType().getMethod("getAsString");
            URL endpoint = URI.create("http://localhost").toURL();

            Object uncompressed = response.newInstance(endpoint, 200, AUTH_RESPONSE.getBytes(StandardCharsets.UTF_8),
                Map.of("Content-Type", List.of("application/json")));
            assertEquals(AUTH_RESPONSE, asString.invoke(decodedContent.invoke(uncompressed)));

            // Independently encoded fixtures containing the same response body.
            var compressedBodies = Map.of(
                "gzip", "H4sIAAAAAAAACqtWKi5JLCktVrJSys9WquWqHuWP8kf5I4YPAILOCCAABAAA",
                "deflate", "eJyrViouSSwpLVayUsrPVqrlqh7lj/JH+SOGDwDUflCQ",
                "br", "G/8D+I3TFfMjhPVTSpG3vVbQWetTlPRWA1RgU01lAA==",
                "zstd", "KLUv/WAAA70AAIB7InN0YXR1cyI6Im9rIn0KAQDaTzWX"
            );
            for (var fixture : compressedBodies.entrySet()) {
                Object compressed = response.newInstance(endpoint, 200, Base64.getDecoder().decode(fixture.getValue()),
                    Map.of("Content-Type", List.of("application/json"), "Content-Encoding", List.of(fixture.getKey())));
                assertEquals(AUTH_RESPONSE, asString.invoke(decodedContent.invoke(compressed)), fixture.getKey());
            }
        }

        assertEquals(List.of(), missingClasses);
    }
}
