package com.rtm516.mcxboxbroadcast.bootstrap.standalone;

import com.rtm516.mcxboxbroadcast.core.BuildData;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.SessionManager;
import net.minecrell.terminalconsole.SimpleTerminalConsole;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;

import java.util.Arrays;
import java.util.Locale;

public class StandaloneLoggerImpl extends SimpleTerminalConsole implements Logger {
    private final org.slf4j.Logger logger;
    private final String prefixString;

    public StandaloneLoggerImpl(org.slf4j.Logger logger) {
        this(logger, "");
    }

    public StandaloneLoggerImpl(org.slf4j.Logger logger, String prefixString) {
        this.logger = logger;
        this.prefixString = prefixString;
    }

    @Override
    public void info(String message) {
        logger.info(prefix(message));
    }

    @Override
    public void warn(String message) {
        logger.warn(prefix(message));
    }

    @Override
    public void error(String message) {
        logger.error(prefix(message));
    }

    @Override
    public void error(String message, Throwable ex) {
        logger.error(prefix(message), ex);
    }

    @Override
    public void debug(String message) {
        logger.debug(prefix(message));
    }

    @Override
    public Logger prefixed(String prefixString) {
        return new StandaloneLoggerImpl(logger, prefixString);
    }

    private String prefix(String message) {
        if (prefixString.isEmpty()) {
            return message;
        } else {
            return "[" + prefixString + "] " + message;
        }
    }

    public void setDebug(boolean debug) {
        Configurator.setLevel(logger.getName(), debug ? Level.DEBUG : Level.INFO);
    }

    @Override
    protected boolean isRunning() {
        return true;
    }

    @Override
    protected void runCommand(String command) {
        String[] parts = command.strip().split("\\s+");
        int offset = parts[0].equalsIgnoreCase("mcxboxbroadcast") ? 1 : 0;
        if (parts.length == offset || parts[offset].isEmpty()) {
            return;
        }

        String commandNode = parts[offset].toLowerCase(Locale.ROOT);
        String[] args = Arrays.copyOfRange(parts, offset + 1, parts.length);

        try {
            switch (commandNode) {
                case "stop", "exit" -> shutdown();
                case "restart" -> {
                    if (!StandaloneMain.restart()) {
                        warn("MCXboxBroadcast has not finished configuring.");
                    }
                }
                case "dumpsession" -> {
                    SessionManager manager = readyManager();
                    if (manager != null) {
                        info("Writing shareable session summaries to 'lastSessionResponse.json' and 'currentSessionResponse.json'");
                        manager.dumpSession();
                    }
                }
                case "accounts" -> {
                    String action = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
                    if (action.isEmpty() || (("add".equals(action) || "remove".equals(action)) && args.length < 2)) {
                        warn("Usage:");
                        warn("accounts list");
                        warn("accounts add/remove <sub-session-id>");
                        return;
                    }

                    SessionManager manager = readyManager();
                    if (manager == null) {
                        return;
                    }
                    switch (action) {
                        case "list" -> manager.listSessions();
                        case "add" -> manager.addSubSession(args[1]);
                        case "remove" -> manager.removeSubSession(args[1]);
                        default -> warn("Unknown accounts command: " + args[0]);
                    }
                }
                case "version" -> info("MCXboxBroadcast Standalone " + BuildData.VERSION);
                case "help" -> {
                    info("Available commands:");
                    info("stop (exit) - Stop broadcasting and exit");
                    info("restart - Restart the application");
                    info("dumpsession - Write shareable session summaries");
                    info("accounts list - List sub-accounts");
                    info("accounts add <sub-session-id> - Add a sub-account");
                    info("accounts remove <sub-session-id> - Remove a sub-account");
                    info("version - Display the version");
                }
                default -> warn("Unknown command: " + commandNode);
            }
        } catch (Exception e) {
            error("Failed to execute command", e);
        }
    }

    private SessionManager readyManager() {
        SessionManager manager = StandaloneMain.readyManager();
        if (manager == null) {
            warn("The Xbox session is not ready.");
        }
        return manager;
    }

    @Override
    protected void shutdown() {
        StandaloneMain.stop();
        System.exit(0);
    }
}
