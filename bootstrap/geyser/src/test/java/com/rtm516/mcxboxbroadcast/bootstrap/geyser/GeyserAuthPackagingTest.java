package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import com.rtm516.mcxboxbroadcast.core.Constants;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.msa.model.MsaToken;
import net.raphimc.minecraftauth.playfab.model.PlayFabEntityToken;
import net.raphimc.minecraftauth.playfab.model.PlayFabToken;
import net.raphimc.minecraftauth.xbl.model.XblUserProfile;
import net.raphimc.minecraftauth.xbl.model.XblXstsToken;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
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

    @Test
    void packagedAuthPublishesAReadyManagerFromCachedCredentials() throws Exception {
        long expires = Long.MAX_VALUE;
        var cached = BedrockAuthManager.create(MinecraftAuth.createHttpClient(), Constants.BEDROCK_CODEC.getMinecraftVersion())
                .login(new MsaToken(expires, "access", "refresh"));
        cached.getXboxLiveXstsToken().set(new XblXstsToken(expires, "xsts", "hash"));
        cached.getPlayFabToken().set(new PlayFabToken(
                new PlayFabEntityToken(expires, "entity", "entity-id", "type"), "playfab-id", "ticket"));
        cached.getXboxUserProfile().set(new XblUserProfile("123", Map.of("Gamertag", "Packaged Fixture")));
        var data = new AtomicReference<>(BedrockAuthManager.toJson(cached).toString());

        URL jar = Path.of(System.getProperty("mcxboxbroadcast.extensionJar")).toUri().toURL();
        try (var extension = new URLClassLoader(new URL[]{jar}, ClassLoader.getPlatformClassLoader())) {
            String core = "com.rtm516.mcxboxbroadcast.core.";
            var authType = extension.loadClass(core + "AuthManager");
            var notificationsType = extension.loadClass(core + "notifications.NotificationManager");
            var storageType = extension.loadClass(core + "storage.StorageManager");
            var loggerType = extension.loadClass(core + "Logger");
            Object logger = Proxy.newProxyInstance(extension, new Class<?>[]{loggerType}, (proxy, method, args) -> {
                if (method.getName().equals("prefixed")) {
                    return proxy;
                }
                throw new AssertionError("Unexpected auth diagnostic: " + args[0]);
            });
            Object storage = Proxy.newProxyInstance(extension, new Class<?>[]{storageType}, (proxy, method, args) -> {
                if (!method.getName().equals("cache")) {
                    throw new AssertionError("Unexpected storage call: " + method.getName());
                }
                if (args == null) {
                    return data.get();
                }
                data.set((String) args[0]);
                return null;
            });

            Object auth = authType.getConstructor(notificationsType, storageType, loggerType).newInstance(null, storage, logger);
            var getManager = authType.getMethod("getManager");
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            // Cloudburst's vector service must resolve from the same JAR as the packaged codec.
            thread.setContextClassLoader(extension);
            try {
                assertSame(getManager.invoke(auth), getManager.invoke(auth));
                assertEquals("Packaged Fixture", authType.getMethod("getGamertag").invoke(auth));
                assertEquals("ticket", authType.getMethod("getPlayfabSessionTicket").invoke(auth));
            } finally {
                thread.setContextClassLoader(previous);
            }
        }
    }
}
