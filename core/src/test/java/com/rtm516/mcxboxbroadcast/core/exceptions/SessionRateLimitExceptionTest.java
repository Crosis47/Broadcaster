package com.rtm516.mcxboxbroadcast.core.exceptions;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SessionRateLimitExceptionTest {
    @Test
    void parsesDelaySecondsAndHttpDate() {
        Instant now = Instant.parse("2026-12-01T12:00:00Z");
        assertEquals(Duration.ofSeconds(95), SessionRateLimitException.parseRetryAfter("95", now));
        assertEquals(Duration.ofSeconds(90), SessionRateLimitException.parseRetryAfter("Tue, 1 Dec 2026 12:01:30 GMT", now));
        assertEquals(Duration.ZERO, SessionRateLimitException.parseRetryAfter("Tue, 1 Dec 2026 11:59:00 GMT", now));
        assertEquals(Duration.ZERO, SessionRateLimitException.parseRetryAfter("invalid", now));
    }
}
