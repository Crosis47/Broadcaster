package com.rtm516.mcxboxbroadcast.bootstrap.standalone;

import com.rtm516.mcxboxbroadcast.core.BroadcastLifecycle;
import com.rtm516.mcxboxbroadcast.core.BuildData;
import com.rtm516.mcxboxbroadcast.core.Constants;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.SessionInfo;
import com.rtm516.mcxboxbroadcast.core.SessionManager;
import com.rtm516.mcxboxbroadcast.core.configs.ConfigLoader;
import com.rtm516.mcxboxbroadcast.core.configs.CoreConfig;
import com.rtm516.mcxboxbroadcast.core.notifications.SlackNotificationManager;
import com.rtm516.mcxboxbroadcast.core.ping.PingUtil;
import com.rtm516.mcxboxbroadcast.core.storage.FileStorageManager;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

public class StandaloneMain {
    private static volatile BroadcastLifecycle lifecycle;

    public static void main(String[] args) {
        var logger = new StandaloneLoggerImpl(LoggerFactory.getLogger(StandaloneMain.class));

        logger.info("Starting MCXboxBroadcast Standalone " + BuildData.VERSION + " for Bedrock " + Constants.BEDROCK_CODEC.getMinecraftVersion() + " (" + Constants.BEDROCK_CODEC.getProtocolVersion() + ")");

        BroadcastLifecycle broadcast;
        try {
            CoreConfig config = ConfigLoader.loadConfig(new File("config.yml"), "Standalone");
            logger.setDebug(config.debugMode());
            SessionInfo details = new SessionInfo(config.session().sessionInfo());
            String host = config.session().remoteAddress();
            details.setIp("auto".equals(host) ? "127.0.0.1" : host);
            details.setPort(ConfigLoader.resolveRemotePort(config.session().remotePort(), () -> 19132));
            var notifications = new SlackNotificationManager(logger, config.notifications());
            broadcast = new BroadcastLifecycle(config, logger,
                () -> BroadcastLifecycle.createManager(new FileStorageManager("./cache", "./screenshot.jpg"), notifications, logger),
                details, generation -> {},
                generation -> updateSessionInfo(generation, config.session()), true);
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            logger.error("Failed to configure MCXboxBroadcast Standalone. " + e.getMessage());
            System.exit(1);
            return;
        }

        lifecycle = broadcast;
        Runtime.getRuntime().addShutdownHook(new Thread(StandaloneMain::stop, "MCXboxBroadcast Shutdown"));
        if (!broadcast.restart()) {
            System.exit(1);
            return;
        }
        logger.start();
    }

    static boolean restart() {
        BroadcastLifecycle broadcast = lifecycle;
        if (broadcast == null) {
            return false;
        }
        broadcast.restart();
        return true;
    }

    static void stop() {
        BroadcastLifecycle broadcast = lifecycle;
        if (broadcast != null) {
            broadcast.stop();
        }
    }

    static SessionManager readyManager() {
        BroadcastLifecycle broadcast = lifecycle;
        var generation = broadcast == null ? null : broadcast.current();
        return generation == null ? null : generation.readyManager();
    }

    private static void updateSessionInfo(BroadcastLifecycle.Generation generation, CoreConfig.SessionConfig config) {
        if (!config.queryServer()) {
            return;
        }
        var target = generation.target();
        try {
            PongData pong = generation.probe(() -> PingUtil.ping(target, 1500, TimeUnit.MILLISECONDS)).get();
            generation.updateDetails(details -> {
                details.setHostName(pong.levelName());
                details.setWorldName(pong.serverName());
                details.setPlayers(pong.playerCount());
                details.setMaxPlayers(pong.maxPlayerCount());

                // The game type IDs match the order of the game modes.
                var gameModes = CoreConfig.SessionConfig.SessionInfo.GameMode.values();
                if (pong.gameType() >= 0 && pong.gameType() < gameModes.length) {
                    details.setGameMode(gameModes[pong.gameType()]);
                }
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (CancellationException ignored) {
            // This generation was stopped while waiting for status.
        } catch (ExecutionException e) {
            boolean useConfig = config.configFallback();
            generation.ifActive(() -> {
                Logger sessionLogger = generation.logger();
                String fallback = useConfig ? " Using configured session information." : " Keeping the current session information.";
                sessionLogger.warn(PingUtil.describeProbeFailure(target, e) + fallback);
                sessionLogger.debug(sessionLogger.getStackTrace(e));
            });
            if (useConfig) {
                var saved = config.sessionInfo();
                generation.updateDetails(details -> {
                    details.setHostName(saved.hostName());
                    details.setWorldName(saved.worldName());
                    details.setPlayers(saved.players());
                    details.setMaxPlayers(saved.maxPlayers());
                    details.setGameMode(saved.gameMode());
                });
            }
        }
    }
}
