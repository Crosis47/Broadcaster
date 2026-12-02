package com.rtm516.mcxboxbroadcast.core.ping;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PingUtilTest {
    @Test
    void emptyStatusResponseStillMeansSignalingIsReachable() throws Exception {
        HttpServer server = startEndpoint(200);
        try {
            var address = server.getAddress();
            assertNull(PingUtil.probe(address, 10, TimeUnit.SECONDS).get().motd());

            var failure = assertThrows(ExecutionException.class, () -> PingUtil.ping(address, 10, TimeUnit.SECONDS).get());
            String message = PingUtil.describeProbeFailure(address, failure);
            assertTrue(message.contains("answered /v1/join without server status"), message);
            assertTrue(message.contains("session.query-server"), message);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void missingJoinRouteReportsTheSignalingAddressAndConfigurationKeys() throws Exception {
        HttpServer server = startEndpoint(404);
        try {
            var address = server.getAddress();
            var failure = assertThrows(ExecutionException.class, () -> PingUtil.probe(address, 10, TimeUnit.SECONDS).get());
            String message = PingUtil.describeProbeFailure(address, failure);
            assertTrue(message.contains(PingUtil.endpointAddress(address) + " (/v1/join)"), message);
            assertTrue(message.contains("404"), message);
            assertTrue(message.contains("session.remote-address and session.remote-port"), message);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refusedTcpConnectionRetainsTheUnderlyingFailure() throws Exception {
        InetSocketAddress address;
        try (var listener = new ServerSocket()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            address = (InetSocketAddress) listener.getLocalSocketAddress();
        }

        var failure = assertThrows(ExecutionException.class, () -> PingUtil.probe(address, 10, TimeUnit.SECONDS).get());
        String message = PingUtil.describeProbeFailure(address, failure);
        assertTrue(message.contains(PingUtil.endpointAddress(address) + " (/v1/join)"), message);
        assertTrue(message.toLowerCase(Locale.ROOT).contains("connection refused"), message);
    }

    private static HttpServer startEndpoint(int status) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/join", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, -1);
            }
        });
        server.start();
        return server;
    }
}
