package com.rtm516.mcxboxbroadcast.core.ping;

import com.rtm516.mcxboxbroadcast.core.Constants;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPClientSignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

public class PingUtil {
    /**
     * Get the server status from its NetherNet HTTP signaling
     *
     * @param server The server to ping
     * @param timeout The time to wait for a response
     * @param timeUnit The unit of the timeout
     * @return The server status
     */
    public static CompletableFuture<PongData> ping(InetSocketAddress server, long timeout, TimeUnit timeUnit) {
        var probe = probe(server, timeout, timeUnit);
        var status = probe.thenApply(result -> {
            PongData motd = result.motd();
            if (motd == null) {
                throw new CompletionException(new NoStatusException());
            }
            return motd;
        });
        status.whenComplete((pong, error) -> {
            if (status.isCancelled()) {
                probe.cancel(true);
            }
        });
        return status;
    }

    public static InetSocketAddress signalingAddress(String host, int port) {
        try {
            if (port >= 1 && port <= 65535 && new URI("https", null, host, port, null, null, null).getHost() != null) {
                return InetSocketAddress.createUnresolved(host, port);
            }
        } catch (URISyntaxException ignored) {
            // Report which setting to correct without echoing an invalid address.
        }
        throw new IllegalArgumentException(
            "Use a hostname or IP in session.remote-address (or -Dmcxboxbroadcast.remote.address) and a valid signaling TCP port.");
    }

    /** A signaling endpoint can accept joins without publishing status data. */
    public static CompletableFuture<NetherNetHTTPClientSignaling.Probe> probe(InetSocketAddress server, long timeout, TimeUnit timeUnit) {
        try {
            return NetherNetHTTPClientSignaling.probe(server, Constants.HTTP_SIGNALING, Long.toUnsignedString(ThreadLocalRandom.current().nextLong()))
                .orTimeout(timeout, timeUnit);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    public static String endpointAddress(InetSocketAddress server) {
        String host = server.getHostString();
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        return host + ":" + server.getPort();
    }

    public static String describeProbeFailure(InetSocketAddress server, Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String address = endpointAddress(server);
        if (cause instanceof NoStatusException) {
            return "NetherNet signaling at " + address + " answered /v1/join without server status. "
                + "Set session.query-server to false to use configured session information.";
        }
        String reason = cause.getMessage();
        if (reason == null || reason.isBlank()) {
            reason = cause.getClass().getSimpleName();
        }
        return "NetherNet HTTP(S) signaling probe failed at " + address + " (/v1/join). " + reason
            + ". Check that session.remote-address and session.remote-port point to the signaling hostname and TCP port.";
    }

    private static final class NoStatusException extends IOException {
        NoStatusException() {
            super("No server status in signaling response");
        }
    }
}
