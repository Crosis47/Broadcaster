package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import org.geysermc.geyser.api.extension.Extension;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLEngine;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeyserTlsPackagingTest {
    private static final String NETTY = "com.rtm516.mcxboxbroadcast.shaded.io.netty.";
    private static final String NETTY_SSL = NETTY + "handler.ssl.";
    private static final String HOST_NO_OPENSSL = "io.netty.handler.ssl.noOpenSsl";
    private static final String EXTENSION_NO_OPENSSL = NETTY_SSL + "noOpenSsl";

    @Test
    void packagedExtensionSelectsJavaTlsWithoutProbingForNativeOpenSsl() throws Exception {
        URL jar = Path.of(System.getProperty("mcxboxbroadcast.extensionJar")).toUri().toURL();
        URL geyserApi = Extension.class.getProtectionDomain().getCodeSource().getLocation();
        List<String> nativeLookups = new ArrayList<>();
        String originalHostSetting = System.getProperty(HOST_NO_OPENSSL);
        String originalExtensionSetting = System.clearProperty(EXTENSION_NO_OPENSSL);

        try (var host = new URLClassLoader(new URL[]{geyserApi}, ClassLoader.getPlatformClassLoader());
             var extension = new URLClassLoader(new URL[]{jar}, host) {
                 @Override
                 protected Class<?> findClass(String name) throws ClassNotFoundException {
                     if (name.startsWith(NETTY + "internal.tcnative.")) {
                         nativeLookups.add(name);
                     }
                     return super.findClass(name);
                 }
             }) {
            Class.forName(MCXboxBroadcastExtension.class.getName(), true, extension).getConstructor().newInstance();

            // Cloudburst's Xbox signaling builds its TLS context with these default settings.
            var builder = extension.loadClass(NETTY_SSL + "SslContextBuilder");
            Object context = builder.getMethod("build").invoke(builder.getMethod("forClient").invoke(null));
            assertEquals(NETTY_SSL + "JdkSslClientContext", context.getClass().getName());

            var allocator = extension.loadClass(NETTY + "buffer.ByteBufAllocator");
            SSLEngine engine = (SSLEngine) context.getClass().getMethod("newEngine", allocator)
                .invoke(context, allocator.getField("DEFAULT").get(null));
            assertTrue(engine.getUseClientMode());
            assertEquals(List.of(), nativeLookups);
            assertEquals(originalHostSetting, System.getProperty(HOST_NO_OPENSSL));
        } finally {
            if (originalExtensionSetting == null) {
                System.clearProperty(EXTENSION_NO_OPENSSL);
            } else {
                System.setProperty(EXTENSION_NO_OPENSSL, originalExtensionSetting);
            }
        }
    }
}
