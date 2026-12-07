package com.rtm516.mcxboxbroadcast.core.ping;

import com.rtm516.mcxboxbroadcast.core.configs.ConfigLoader;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PingUtilTest {
    @Test
    void usesCustomTcpSignalingPortWithSeparateUdpListener() throws Exception {
        try (var signaling = reserveSignalingPort();
             var bedrock = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            HttpServer server = signaling.server();
            server.createContext("/v1/join", exchange -> {
                try (exchange) {
                    byte[] response = "{\"name\":\"TCP status\",\"players\":4,\"maxPlayers\":12}"
                        .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            server.start();
            int port = ConfigLoader.resolveRemotePort(Integer.toString(server.getAddress().getPort()), bedrock::getLocalPort);
            assertNotEquals(bedrock.getLocalPort(), port);
            var target = PingUtil.signalingAddress("127.0.0.1", port);
            var pong = PingUtil.ping(target, 10, TimeUnit.SECONDS).get();
            assertEquals(4, pong.playerCount());
            assertEquals(12, pong.maxPlayerCount());
        }
    }

    private static SignalingPort reserveSignalingPort() throws IOException {
        for (int attempts = 10; ; attempts--) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            try {
                // A port selected by the TCP allocator may already be in use by UDP.
                return new SignalingPort(server, new DatagramSocket(server.getAddress()));
            } catch (SocketException e) {
                server.stop(0);
                if (!(e instanceof BindException) || attempts == 1) {
                    throw e;
                }
            }
        }
    }

    private record SignalingPort(HttpServer server, DatagramSocket udpReservation) implements AutoCloseable {
        @Override public void close() {
            server.stop(0);
            udpReservation.close();
        }
    }

    @Test
    void cancelledStatusCannotCompleteWithALateReply() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requested = new CountDownLatch(1);
        var reply = new CountDownLatch(1);
        server.createContext("/v1/join", exchange -> {
            try (exchange) {
                requested.countDown();
                if (reply.await(10, TimeUnit.SECONDS)) {
                    exchange.sendResponseHeaders(200, -1);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            var status = PingUtil.ping(server.getAddress(), 10, TimeUnit.SECONDS);
            assertTrue(requested.await(5, TimeUnit.SECONDS), "The TCP request should be in flight");
            assertTrue(status.cancel(true));
            reply.countDown();
            assertThrows(CancellationException.class, status::join);
        } finally {
            reply.countDown();
            server.stop(0);
        }
    }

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
