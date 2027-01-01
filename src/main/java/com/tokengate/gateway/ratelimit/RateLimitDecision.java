package com.tokengate.gateway.ratelimit;

public record RateLimitDecision(
        boolean allowed,
        String reason,
        long retryAfterSeconds,
        long epochMinute
) {
}
