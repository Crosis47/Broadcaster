package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class GeyserRelayShutdownPackagingTest {
    private static final String CORE_PACKAGE = "com.rtm516.mcxboxbroadcast.core.";
    private static final String RELAY_CLASS = CORE_PACKAGE + "nethernet.HttpRelaySignaling";
    private static final String SHADED_PACKAGE = "com.rtm516.mcxboxbroadcast.shaded.";
    private static final String SIGNALING_PACKAGE = SHADED_PACKAGE + "org.cloudburstmc.netty.channel.nethernet.signaling.";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void idleSessionShutsDownWithoutLoadingJoinOrLoginClasses(boolean legacyConstructor) throws Exception {
        URL jar = Path.of(System.getProperty("mcxboxbroadcast.extensionJar")).toUri().toURL();
        var shuttingDown = new AtomicBoolean();
        var lateLookups = new ConcurrentLinkedQueue<String>();

        try (var extension = new URLClassLoader(new URL[]{jar}, ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (shuttingDown.get() && (name.equals(RELAY_CLASS + "$PendingOffer")
                    || name.equals(RELAY_CLASS + "$OfferKey")
                    || name.equals(CORE_PACKAGE + "SessionManager$PendingLogin")
                    || name.equals(SIGNALING_PACKAGE + "NetherNetHTTPClientSignaling"))) {
                    lateLookups.add(name);
                    throw new ClassNotFoundException(name);
                }
                return super.findClass(name);
            }
        }) {
            Class<?> loggerType = extension.loadClass(CORE_PACKAGE + "Logger");
            Class<?> historyType = extension.loadClass(CORE_PACKAGE + "storage.StorageManager$PlayerHistoryStorage");
            Object logger = Proxy.newProxyInstance(extension, new Class<?>[]{loggerType},
                (proxy, method, args) -> method.getReturnType() == loggerType ? proxy : null);
            BiConsumer<Object, Throwable> disconnected = (relay, cause) -> fail("Intentional shutdown must not request recovery");
            Class<?> relayType = extension.loadClass(RELAY_CLASS);
            var target = InetSocketAddress.createUnresolved("localhost", 19132);
            Object relay = legacyConstructor
                ? relayType.getConstructor(long.class, String.class, InetSocketAddress.class, historyType, boolean.class, loggerType)
                    .newInstance(1L, "test", target, null, false, logger)
                : relayType.getConstructor(long.class, String.class, InetSocketAddress.class, historyType, boolean.class, loggerType, BiConsumer.class)
                    .newInstance(1L, "test", target, null, false, logger, disconnected);

            Class<?> managerType = extension.loadClass(CORE_PACKAGE + "SessionManager");
            Class<?> storageType = extension.loadClass(CORE_PACKAGE + "storage.StorageManager");
            Class<?> notificationsType = extension.loadClass(CORE_PACKAGE + "notifications.NotificationManager");
            Object manager = managerType.getConstructor(storageType, notificationsType, loggerType).newInstance(null, null, logger);
            var signalingField = managerType.getSuperclass().getDeclaredField("signaling");
            signalingField.setAccessible(true);
            signalingField.set(manager, relay);
            var shutdown = managerType.getMethod("shutdown");
            var scheduledWorker = (ExecutorService) managerType.getMethod("scheduledThread").invoke(manager);
            var loginWorkerField = managerType.getDeclaredField("loginExecutor");
            loginWorkerField.setAccessible(true);
            var loginWorker = (ExecutorService) loginWorkerField.get(manager);

            Class<?> executorGroupType = extension.loadClass(SHADED_PACKAGE + "io.netty.util.concurrent.EventExecutorGroup");
            var isShuttingDown = executorGroupType.getMethod("isShuttingDown");
            var shutdownGracefully = executorGroupType.getMethod("shutdownGracefully", long.class, long.class, TimeUnit.class);
            var eventLoopField = extension.loadClass(SIGNALING_PACKAGE + "AbstractNetherNetXboxSignaling").getDeclaredField("eventLoopGroup");
            eventLoopField.setAccessible(true);
            ExecutorService eventLoop = (ExecutorService) eventLoopField.get(relay);

            try {
                shuttingDown.set(true);
                shutdown.invoke(manager);
                shutdown.invoke(manager);
                assertTrue((boolean) isShuttingDown.invoke(eventLoop));
                assertTrue(eventLoop.awaitTermination(8, TimeUnit.SECONDS));
                assertEquals(List.of(), List.copyOf(lateLookups));
                assertTrue(scheduledWorker.isShutdown());
                assertTrue(loginWorker.isShutdown());
            } finally {
                shuttingDown.set(false);
                scheduledWorker.shutdownNow();
                loginWorker.shutdownNow();
                shutdownGracefully.invoke(eventLoop, 0L, 0L, TimeUnit.SECONDS);
                assertTrue(eventLoop.awaitTermination(8, TimeUnit.SECONDS));
            }
        }
    }
}
