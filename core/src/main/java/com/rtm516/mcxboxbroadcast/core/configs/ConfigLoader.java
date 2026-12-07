package com.rtm516.mcxboxbroadcast.core.configs;

import com.rtm516.mcxboxbroadcast.core.Constants;
import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.interfaces.InterfaceDefaultOptions;
import org.spongepowered.configurate.objectmapping.meta.Processor;
import org.spongepowered.configurate.transformation.ConfigurationTransformation;
import org.spongepowered.configurate.transformation.TransformAction;
import org.spongepowered.configurate.yaml.NodeStyle;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.File;
import java.util.function.IntSupplier;

import static org.spongepowered.configurate.NodePath.path;
import static org.spongepowered.configurate.transformation.TransformAction.remove;
import static org.spongepowered.configurate.transformation.TransformAction.rename;

public class ConfigLoader {
    private static final ConfigurationTransformation.Versioned TRANSFORMER = ConfigurationTransformation.versionedBuilder()
        .versionKey("config-version")
        .addVersion(2, ConfigurationTransformation.builder()
            // Extension only settings
            .addAction(path("remote-address"), moveTo("session"))
            .addAction(path("remote-port"), moveTo("session"))
            .addAction(path("update-interval"), moveTo("session"))

            // Standalone only settings
            .addAction(path("suppress-session-update-info"), rename("suppress-session-update-message"))
            .addAction(path("debug-log"), rename("debug-mode"))

            // Shared settings
            .addAction(path("slack-webhook"), rename("notifications"))
            .addAction(path("friend-sync", "should-expire"), renameAndMove("friend-sync", "expiry", "enabled"))
            .addAction(path("friend-sync", "expire-days"), renameAndMove("friend-sync", "expiry", "days"))
            .addAction(path("friend-sync", "expire-check"), renameAndMove("friend-sync", "expiry", "check"))

            .build())
        .addVersion(3, ConfigurationTransformation.empty())
        .addVersion(4, ConfigurationTransformation.empty())
        .addVersion(5, ConfigurationTransformation.builder()
            .addAction(path("friend-sync", "auto-follow"), rename("auto-friend"))
            .addAction(path("friend-sync", "auto-unfollow"), remove())
            .build())
        .addVersion(6, ConfigurationTransformation.builder()
            .addAction(path("session", "ice-port-range"), remove())
            .build())
        .addVersion(7, ConfigurationTransformation.builder()
            .addAction(path("session"), (path, value) -> {
                ConfigurationNode sessionInfo = value.node("session-info");
                if (sessionInfo.hasChild("ip")) {
                    // Standalone, the server address moved out of session-info
                    value.node("remote-address").from(sessionInfo.node("ip"));
                    value.node("remote-port").from(sessionInfo.node("port"));
                    sessionInfo.removeChild("ip");
                    sessionInfo.removeChild("port");
                } else {
                    // Extension, these were the public address to broadcast so reset them to auto
                    value.removeChild("remote-address");
                    value.removeChild("remote-port");
                }
                return null;
            })
            .build())
        .addVersion(8, ConfigurationTransformation.empty())
        .addVersion(9, ConfigurationTransformation.builder()
            .addAction(path("session", "web-query-fallback"), remove())
            .build())
        .build();

    public static CoreConfig loadConfig(File configFile, String platformName) throws ConfigurateException {
        YamlConfigurationLoader loader = createLoader(configFile, platformName);

        CommentedConfigurationNode node = loader.load();
        boolean originallyEmpty = !configFile.exists() || node.isNull();

        int currentVersion = TRANSFORMER.version(node);
        if (configFile.isFile() && currentVersion < Constants.CONFIG_VERSION) {
            YamlComments.retain(configFile.toPath(), node);
        }
        TRANSFORMER.apply(node);
        int newVersion = TRANSFORMER.version(node);

        // Apply JVM overrides to a separate tree so even a migration never saves them.
        CommentedConfigurationNode effective = node.copy();
        applyProperty(effective, "mcxboxbroadcast.remote.address", "session", "remote-address");
        applyProperty(effective, "mcxboxbroadcast.remote.port", "session", "remote-port");
        CoreConfig config = effective.require(CoreConfig.class);
        resolveRemotePort(config.session().remotePort(), () -> 19132);

        if (originallyEmpty || currentVersion != newVersion) {
            CommentedConfigurationNode defaults = CommentedConfigurationNode.root(loader.defaultOptions());
            defaults.set(node.require(CoreConfig.class));
            node.mergeFrom(defaults);
            loader.save(node);
        }

        return config;
    }

    public static int resolveRemotePort(String configured, IntSupplier autoPort) {
        if ("auto".equals(configured)) {
            int port = autoPort.getAsInt();
            if (port >= 1 && port <= 65535) {
                return port;
            }
            throw new IllegalArgumentException("The automatic signaling TCP port is invalid. Set session.remote-port explicitly.");
        }
        try {
            int port = Integer.parseInt(configured);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // Report the effective config setting below.
        }
        throw new IllegalArgumentException(
            "session.remote-port (or -Dmcxboxbroadcast.remote.port) must be auto or a TCP port from 1 to 65535.");
    }

    private static void applyProperty(ConfigurationNode node, String property, Object... path) throws ConfigurateException {
        String value = System.getProperty(property, "");
        if (!value.isEmpty()) {
            node.node(path).set(value);
        }
    }

    private static YamlConfigurationLoader createLoader(File configFile, String platformName) {
        return YamlConfigurationLoader.builder()
            .file(configFile)
            .commentsEnabled(true)
            .indent(2)
            .nodeStyle(NodeStyle.BLOCK)
            .defaultOptions(options -> InterfaceDefaultOptions.addTo(options, builder -> {
                builder.addProcessor(ExcludePlatform.class, excludePlatform(platformName));
            }))
            .build();
    }

    private static Processor.Factory<ExcludePlatform, Object> excludePlatform(String thisPlatform) {
        return (data, fieldType) -> (value, destination) -> {
            for (String platform : data.platforms()) {
                if (thisPlatform.equals(platform)) {
                    //noinspection DataFlowIssue
                    destination.parent().removeChild(destination.key());
                    break;
                }
            }
        };
    }

    private static TransformAction renameAndMove(String... newPath) {
        return (path, value) -> newPath.clone();
    }

    private static TransformAction moveTo(String... newPath) {
        return (path, value) -> {
            Object[] arr = path.array();
            if (arr.length == 0) {
                throw new ConfigurateException(value, "The root node cannot be renamed!");
            } else {
                // create a new array with space for newPath segments + the original last segment
                Object[] result = new Object[newPath.length + 1];
                System.arraycopy(newPath, 0, result, 0, newPath.length);
                result[newPath.length] = arr[arr.length - 1];
                return result;
            }
        };
    }
}
