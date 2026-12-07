package com.rtm516.mcxboxbroadcast.core.nethernet;

import com.rtm516.mcxboxbroadcast.core.Logger;
import org.cloudburstmc.netty.channel.nethernet.signaling.IceServerInfo;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPClientSignaling;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HttpRelaySignalingTest {
    private static final String OFFER = "v=0\r\ns=private-sdp-marker\r\n";
    private static final String ANSWER = "CONNECTRESPONSE 123 v=0\r\ns=answer\r\n";
    private final TestRelay relay = new TestRelay();

    @AfterEach
    void stop() throws Exception {
        relay.close();
        relay.awaitShutdown();
    }

    @Test
    void cancelsProbeAndDiscardsLateCompletionAfterReplacement() throws Exception {
        relay.offer("player", "123");
        TestHttp probing = relay.nextClient();
        relay.offer("player", "123");
        TestHttp posted = relay.nextClient();
        probing.probe.complete(List.of());
        relay.sync();
        assertEquals(1, probing.closeCount);
        assertNull(probing.postedSdp);

        relay.completeProbe(posted);
        relay.offer("player", "123");
        relay.dispatchSignalToPipeline("player", "CANDIDATEADD 123 candidate:1 1 UDP 10 2001:db8::1 19132 typ host");
        TestHttp replacement = relay.nextClient();
        posted.answer.onSignal(ANSWER);
        posted.failure.onFailure("HTTP 503 " + OFFER);
        relay.completeProbe(replacement);
        assertEquals(1, posted.closeCount);
        assertTrue(replacement.postedSdp.contains("2001:db8::1"));
        assertTrue(relay.responses.isEmpty());
        assertEquals(0, relay.historyAttempts());

        replacement.answer.onSignal(ANSWER);
        replacement.failure.onFailure("HTTP 503 " + OFFER);
        replacement.answer.onSignal(ANSWER);
        relay.sync();
        assertEquals(List.of("player " + ANSWER), relay.responses);
        assertEquals(1, replacement.closeCount);
        // Synthetic SDP has no identity, but the answer triggers validation once.
        assertNotNull(relay.historyChecks.poll(5, TimeUnit.SECONDS));
        assertEquals(1, relay.historyAttempts());
        assertTrue(relay.messages.stream().noneMatch(message -> message.contains("private-sdp-marker")));
    }

    @Test
    void closesOnHttpFailureTimeoutAndClientCancellation() throws Exception {
        relay.offer("timeout", "123");
        TestHttp timedOut = relay.nextClient();
        timedOut.probe.completeExceptionally(new HttpTimeoutException("probe timed out"));
        relay.sync();

        relay.offer("failure", "123");
        TestHttp failed = relay.nextClient();
        relay.completeProbe(failed);
        failed.failure.onFailure("HTTP 503 " + OFFER);
        failed.answer.onSignal(ANSWER);
        relay.sync();

        relay.offer("cancelled", "123");
        TestHttp cancelled = relay.nextClient();
        relay.completeProbe(cancelled);
        relay.dispatchSignalToPipeline("cancelled", "CONNECTERROR 123 6");
        cancelled.answer.onSignal(ANSWER);
        relay.sync();

        assertEquals(List.of("timeout CONNECTERROR 123 1", "failure CONNECTERROR 123 6"), relay.responses);
        assertEquals(1, timedOut.closeCount);
        assertEquals(1, failed.closeCount);
        assertEquals(1, cancelled.closeCount);
        assertEquals(0, relay.historyAttempts());
        assertTrue(relay.messages.stream().anyMatch(message -> message.endsWith("HTTP 503")));
        assertTrue(relay.messages.stream().noneMatch(message -> message.contains("private-sdp-marker")));
    }

    @Test
    void activeCloseDisposesEachClientAndSuppressesQueuedAnswerAndHistory() throws Exception {
        relay.offer("posted", "123");
        TestHttp posted = relay.nextClient();
        relay.completeProbe(posted);
        relay.offer("probing", "123");
        TestHttp probing = relay.nextClient();

        CountDownLatch release = new CountDownLatch(1);
        try {
            relay.holdEventLoop(release);
            posted.answer.onSignal(ANSWER); // Queued on the owner before close starts.
            relay.close();
            relay.close();
            probing.probe.complete(List.of());
            posted.failure.onFailure("HTTP 503");
        } finally {
            release.countDown();
        }
        relay.awaitShutdown();

        assertEquals(1, posted.closeCount);
        assertEquals(1, probing.closeCount);
        assertNull(probing.postedSdp);
        assertTrue(relay.responses.isEmpty());
        assertEquals(0, relay.historyAttempts());
    }

    private static final class TestRelay extends HttpRelaySignaling {
        final LinkedBlockingQueue<TestHttp> clients = new LinkedBlockingQueue<>();
        final List<String> responses = new ArrayList<>();
        final List<String> messages;
        final LinkedBlockingQueue<String> historyChecks;

        TestRelay() {
            this(new CopyOnWriteArrayList<>(), new LinkedBlockingQueue<>());
        }

        TestRelay(List<String> messages, LinkedBlockingQueue<String> historyChecks) {
            super(1L, "test", new InetSocketAddress("127.0.0.1", 19132), null, true, new TestLogger(messages, historyChecks),
                (relay, error) -> fail("Intentional shutdown should not request recovery"));
            this.messages = messages;
            this.historyChecks = historyChecks;
        }

        void offer(String sender, String id) {
            dispatchSignalToPipeline(sender, "CONNECTREQUEST " + id + " " + OFFER);
        }

        TestHttp nextClient() throws Exception {
            TestHttp client = clients.poll(5, TimeUnit.SECONDS);
            assertNotNull(client, "Expected an HTTP relay after candidate gathering");
            sync();
            return client;
        }

        void completeProbe(TestHttp client) throws Exception {
            client.probe.complete(List.of());
            sync();
            assertNotNull(client.postedSdp);
        }

        void sync() throws Exception {
            eventLoopGroup.next().submit(() -> {}).get(5, TimeUnit.SECONDS);
        }

        void holdEventLoop(CountDownLatch release) throws Exception {
            CountDownLatch started = new CountDownLatch(1);
            eventLoopGroup.next().execute(() -> {
                started.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail(e);
                }
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
        }

        void awaitShutdown() throws InterruptedException {
            assertTrue(eventLoopGroup.awaitTermination(8, TimeUnit.SECONDS));
        }

        long historyAttempts() {
            return messages.stream().filter(message -> message.startsWith("Unable to record last seen")).count();
        }

        @Override
        NetherNetHTTPClientSignaling newHttpRelay() {
            TestHttp http = new TestHttp();
            clients.add(http);
            return http;
        }

        @Override
        public void sendSignal(String recipient, String signal) {
            assertTrue(eventLoopGroup.next().inEventLoop());
            responses.add(recipient + " " + signal);
        }
    }

    private static final class TestHttp extends NetherNetHTTPClientSignaling {
        // The underlying HTTP request can finish even after the relay cancels its dependent future.
        final CompletableFuture<List<IceServerInfo>> probe = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) { return false; }
        };
        SignalHandler answer;
        FailureHandler failure;
        String postedSdp;
        int closeCount;

        @Override public CompletableFuture<List<IceServerInfo>> connect(SocketAddress address) { return probe; }
        @Override public void setSignalHandler(String id, SignalHandler handler) { answer = handler; }
        @Override public void setFailureHandler(FailureHandler handler) { failure = handler; }
        @Override public void sendDescription(String recipient, String sdp) { postedSdp = sdp; }
        @Override public void close() { closeCount++; }
    }

    private record TestLogger(List<String> messages, LinkedBlockingQueue<String> historyChecks) implements Logger {
        @Override public void info(String message) { messages.add(message); }
        @Override public void warn(String message) { messages.add(message); }
        @Override public void error(String message) { messages.add(message); }
        @Override public void error(String message, Throwable error) { messages.add(message); }
        @Override public Logger prefixed(String prefix) { return this; }

        @Override
        public void debug(String message) {
            messages.add(message);
            if (message.startsWith("Unable to record last seen")) {
                historyChecks.add(message);
            }
        }
    }
}
