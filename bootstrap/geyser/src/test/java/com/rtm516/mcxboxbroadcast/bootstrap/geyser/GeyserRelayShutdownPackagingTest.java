package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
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
    private static final String NETTY_CHANNEL = SHADED_PACKAGE + "io.netty.channel.";
    private static final String SIGNALING_PACKAGE = SHADED_PACKAGE + "org.cloudburstmc.netty.channel.nethernet.signaling.";

    @ParameterizedTest
    @CsvSource({"false, false, false", "true, false, false", "false, true, false", "false, true, true"})
    void shutdownDrainsThePackagedRelay(boolean legacyConstructor, boolean connected, boolean denyOffLoopClose) throws Exception {
        URL jar = Path.of(System.getProperty("mcxboxbroadcast.extensionJar")).toUri().toURL();
        var shuttingDown = new AtomicBoolean();
        var lateLookups = new ConcurrentLinkedQueue<String>();

        try (var extension = new URLClassLoader(new URL[]{jar}, ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (shuttingDown.get() && (name.equals(RELAY_CLASS + "$PendingOffer")
                    || name.equals(RELAY_CLASS + "$OfferKey")
                    || name.equals(CORE_PACKAGE + "SessionManager$PendingLogin")
                    || name.equals(SIGNALING_PACKAGE + "NetherNetHTTPClientSignaling")
                    || denyOffLoopClose && name.equals(NETTY_CHANNEL + "AbstractChannelHandlerContext$11"))) {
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
            var signalingType = extension.loadClass(SIGNALING_PACKAGE + "AbstractNetherNetXboxSignaling");
            var eventLoopField = signalingType.getDeclaredField("eventLoopGroup");
            eventLoopField.setAccessible(true);
            ExecutorService eventLoop = (ExecutorService) eventLoopField.get(relay);

            try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                 var socket = connected ? SocketChannel.open(listener.getLocalSocketAddress()) : null) {
                if (socket != null) {
                    attachConnectedChannel(extension, relay, signalingType, eventLoop, socket);
                }
                shuttingDown.set(true);
                shutdown.invoke(manager);
                assertTrue(eventLoop.isTerminated(), "Shutdown returned before the relay event loop terminated");
                assertTrue(socket == null || !socket.isOpen(), "Shutdown returned with the relay socket open");
                shutdown.invoke(manager);
                assertTrue((boolean) isShuttingDown.invoke(eventLoop));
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

    private static void attachConnectedChannel(URLClassLoader extension, Object relay, Class<?> signalingType,
                                               ExecutorService eventLoop, SocketChannel socket) throws Exception {
        var channelType = extension.loadClass(NETTY_CHANNEL + "Channel");
        var channel = extension.loadClass(NETTY_CHANNEL + "socket.nio.NioSocketChannel")
            .getConstructor(SocketChannel.class).newInstance(socket);
        var groupType = extension.loadClass(NETTY_CHANNEL + "EventLoopGroup");
        var registration = (Future<?>) groupType.getMethod("register", channelType).invoke(eventLoop, channel);
        registration.get(5, TimeUnit.SECONDS);
        var channelField = signalingType.getDeclaredField("channel");
        channelField.setAccessible(true);
        channelField.set(relay, channel);
    }
}
