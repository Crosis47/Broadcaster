package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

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
import org.geysermc.event.subscribe.Subscribe;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.command.Command;
import org.geysermc.geyser.api.command.CommandSource;
import org.geysermc.geyser.api.event.connection.GeyserBedrockPingEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCommandsEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserPostInitializeEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserShutdownEvent;
import org.geysermc.geyser.api.extension.Extension;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public class MCXboxBroadcastExtension implements Extension {
    private volatile BroadcastLifecycle lifecycle;
    private boolean shuttingDown;

    @Subscribe
    public void onCommandDefine(GeyserDefineCommandsEvent event) {
        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("restart")
            .description("Restart the connection to Xbox Live.")
            .executor((source, command, args) -> {
                if (!source.isConsole()) {
                    source.sendMessage("This command can only be ran from the console.");
                    return;
                }

                BroadcastLifecycle broadcast = lifecycle;
                if (broadcast == null) {
                    source.sendMessage("MCXboxBroadcast has not finished configuring.");
                    return;
                }
                broadcast.restart();
            })
            .build());

        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("dumpsession")
            .description("Write shareable session summaries.")
            .executor((source, command, args) -> {
                if (!source.isConsole()) {
                    source.sendMessage("This command can only be ran from the console.");
                    return;
                }

                SessionManager manager = readyManager(source);
                if (manager != null) {
                    manager.logger().info("Writing shareable session summaries to 'lastSessionResponse.json' and 'currentSessionResponse.json'");
                    manager.dumpSession();
                }
            })
            .build());

        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("accounts")
            .description("Manage sub-accounts.")
            .executor((source, command, args) -> {
                if (!source.isConsole()) {
                    source.sendMessage("This command can only be ran from the console.");
                    return;
                }

                if (args.length < 2) {
                    if (args.length == 1 && args[0].equalsIgnoreCase("list")) {
                        SessionManager manager = readyManager(source);
                        if (manager != null) {
                            manager.listSessions();
                        }
                        return;
                    }

                    source.sendMessage("Usage:");
                    source.sendMessage("accounts list");
                    source.sendMessage("accounts add/remove <sub-session-id>");
                    return;
                }

                SessionManager manager = readyManager(source);
                if (manager == null) {
                    return;
                }
                switch (args[0].toLowerCase(Locale.ROOT)) {
                    case "add":
                        manager.addSubSession(args[1]);
                        break;
                    case "remove":
                        manager.removeSubSession(args[1]);
                        break;
                    default:
                        source.sendMessage("Unknown accounts command: " + args[0]);
                }
            })
            .build());

        event.register(Command.builder(this)
            .source(CommandSource.class)
            .name("version")
            .description("Get the version of the extension.")
            .executor((source, command, args) -> {
                source.sendMessage("MCXboxBroadcast Extension " + BuildData.VERSION);
            })
            .build());
    }

    private SessionManager readyManager(CommandSource source) {
        BroadcastLifecycle broadcast = lifecycle;
        var generation = broadcast == null ? null : broadcast.current();
        SessionManager manager = generation == null ? null : generation.readyManager();
        if (manager == null) {
            source.sendMessage("The Xbox session is not ready.");
        }
        return manager;
    }

    @Subscribe
    public synchronized void onPostInitialize(GeyserPostInitializeEvent event) {
        if (shuttingDown || lifecycle != null) {
            return;
        }
        Logger logger = new ExtensionLoggerImpl(this.logger());

        logger.info("Starting MCXboxBroadcast Extension " + BuildData.VERSION + " for Bedrock " + Constants.BEDROCK_CODEC.getMinecraftVersion() + " (" + Constants.BEDROCK_CODEC.getProtocolVersion() + ")");

        // Load the config file
        File configFile = dataFolder().resolve("config.yml").toFile();

        // Ensure the data folder exists
        if (!dataFolder().toFile().exists()) {
            if (!dataFolder().toFile().mkdirs()) {
                logger.error("Failed to create data folder, extension will not start!");
                this.disable();
                return;
            }
        }

        try {
            CoreConfig config = ConfigLoader.loadConfig(configFile, "Extension");
            var listener = this.geyserApi().bedrockListener();
            var geyserConfig = GeyserImpl.getInstance().config();
            String host = config.session().remoteAddress();
            if ("auto".equals(host)) {
                host = listener.address();
                if (host.isEmpty() || host.equals("0.0.0.0") || host.equals("::")) {
                    host = "127.0.0.1";
                }
            }
            int port = ConfigLoader.resolveRemotePort(config.session().remotePort(), () -> {
                int signalingPort = geyserConfig.bedrock().signaling().port();
                return signalingPort > 0 ? signalingPort : listener.port();
            });
            SessionInfo details = new SessionInfo(
                listener.secondaryMotd(), listener.primaryMotd(), this.geyserApi().onlineConnections().size(),
                geyserConfig.motd().maxPlayers(), host, port);
            var notifications = new SlackNotificationManager(logger, config.notifications());
            var broadcast = new BroadcastLifecycle(config,
                () -> new SessionManager(new FileStorageManager(dataFolder().toString(),
                    dataFolder().resolve("screenshot.jpg").toString()), notifications, logger),
                details, this::probeSignaling, generation -> {}, false);
            broadcast.restart();
            lifecycle = broadcast;
        } catch (IOException | IllegalArgumentException e) {
            logger.error("Failed to configure MCXboxBroadcast Extension. " + e.getMessage());
            this.disable();
        }
    }

    @Subscribe
    public synchronized void onShutdown(GeyserShutdownEvent event) {
        shuttingDown = true;
        if (lifecycle != null) {
            lifecycle.stop();
            lifecycle = null;
        }
    }

    @Subscribe
    public void onBedrockPing(GeyserBedrockPingEvent event) {
        BroadcastLifecycle broadcast = lifecycle;
        var generation = broadcast == null ? null : broadcast.current();
        if (generation != null) {
            generation.updateDetails(details -> {
                details.setHostName(event.secondaryMotd());
                details.setWorldName(event.primaryMotd());
                details.setPlayers(event.playerCount());
                details.setMaxPlayers(event.maxPlayerCount());
            });
        }
    }

    private void probeSignaling(BroadcastLifecycle.Generation generation) {
        var target = generation.target();
        generation.probe(() -> PingUtil.probe(target, 10, TimeUnit.SECONDS)).whenComplete((probe, error) -> {
            if (error != null) {
                generation.ifActive(() -> {
                    Logger sessionLogger = generation.logger();
                    sessionLogger.warn(PingUtil.describeProbeFailure(target, error)
                        + " For a local target, check Geyser's built-in signaling startup log.");
                    sessionLogger.debug(sessionLogger.getStackTrace(error));
                });
            }
        });
    }
}
