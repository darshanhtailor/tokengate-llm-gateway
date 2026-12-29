package com.tokengate.gateway.filter;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.tokengate.gateway.ratelimit.RateLimitDecision;
import com.tokengate.gateway.ratelimit.RateLimitService;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    private static final long FIXED_EPOCH_MINUTE = 29_976_720L;

    @Test
    void allowedRequestPassesThroughAndStoresReservationAttributes() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        TenantContext tenant = tenant("FREE", 60, 10_000, true);
        RateLimitDecision allowed = new RateLimitDecision(true, RateLimitService.REASON_OK, 0L, FIXED_EPOCH_MINUTE);
        when(rateLimitService.reserve(any(TenantContext.class), anyInt()))
                .thenReturn(Mono.just(allowed));

        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        MockServerWebExchange exchange = chatExchange(tenant, 400L);
        AtomicBoolean downstreamCalled = new AtomicBoolean(false);
        GatewayFilterChain chain = ex -> {
            downstreamCalled.set(true);
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain))
                .verifyComplete();

        assertTrue(downstreamCalled.get());
        assertEquals(FIXED_EPOCH_MINUTE, exchange.<Long>getAttribute(RateLimitFilter.EPOCH_MINUTE_ATTR));
        int expectedTokens = RateLimitFilter.estimateInputTokens(400L);
        assertEquals(expectedTokens, exchange.<Integer>getAttribute(RateLimitFilter.ESTIMATED_TOKENS_ATTR));
        verify(rateLimitService).reserve(tenant, expectedTokens);
    }

    @Test
    void nonTargetPathBypassesRateLimit() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health").build()
        );
        AtomicBoolean downstreamCalled = new AtomicBoolean(false);

        StepVerifier.create(filter.filter(exchange, ex -> {
            downstreamCalled.set(true);
            return Mono.empty();
        })).verifyComplete();

        assertTrue(downstreamCalled.get());
    }

    @Test
    void missingContentLengthFallsBackWithoutConsumingBody() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        TenantContext tenant = tenant("FREE", 60, 10_000, true);
        when(rateLimitService.reserve(tenant, RateLimitFilter.DEFAULT_ESTIMATED_TOKENS))
                .thenReturn(Mono.just(new RateLimitDecision(true, RateLimitService.REASON_OK, 0L, FIXED_EPOCH_MINUTE)));

        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .body("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
        );
        exchange.getAttributes().put(AuthFilter.TENANT_CONTEXT_ATTR, tenant);

        AtomicBoolean downstreamCalled = new AtomicBoolean(false);
        StepVerifier.create(filter.filter(exchange, ex -> {
            downstreamCalled.set(true);
            return Mono.empty();
        })).verifyComplete();

        assertTrue(downstreamCalled.get());
        assertEquals(RateLimitFilter.DEFAULT_ESTIMATED_TOKENS,
                exchange.<Integer>getAttribute(RateLimitFilter.ESTIMATED_TOKENS_ATTR));
    }

    @Test
    void rpmRejectionReturns429WithRetryAfterAndDoesNotForward() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        TenantContext tenant = tenant("FREE", 1, 10_000, true);
        when(rateLimitService.reserve(any(TenantContext.class), anyInt()))
                .thenReturn(Mono.just(new RateLimitDecision(false, RateLimitService.REASON_RPM, 42L, FIXED_EPOCH_MINUTE)));

        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        MockServerWebExchange exchange = chatExchange(tenant, 120L);
        AtomicBoolean downstreamCalled = new AtomicBoolean(false);

        StepVerifier.create(filter.filter(exchange, ex -> {
            downstreamCalled.set(true);
            return Mono.empty();
        })).verifyComplete();

        assertFalse(downstreamCalled.get());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, exchange.getResponse().getHeaders().getContentType());
        assertEquals("42", exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertEquals(
                "{\"error\":\"rate_limit_exceeded\",\"reason\":\"RPM\"}",
                responseBody(exchange)
        );
    }

    @Test
    void tpmRejectionReturns429WithRetryAfterAndDoesNotForward() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        TenantContext tenant = tenant("FREE", 60, 500, true);
        when(rateLimitService.reserve(any(TenantContext.class), anyInt()))
                .thenReturn(Mono.just(new RateLimitDecision(false, RateLimitService.REASON_TPM, 17L, FIXED_EPOCH_MINUTE)));

        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        MockServerWebExchange exchange = chatExchange(tenant, 2000L);
        AtomicBoolean downstreamCalled = new AtomicBoolean(false);

        StepVerifier.create(filter.filter(exchange, ex -> {
            downstreamCalled.set(true);
            return Mono.empty();
        })).verifyComplete();

        assertFalse(downstreamCalled.get());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, exchange.getResponse().getHeaders().getContentType());
        assertEquals("17", exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertEquals(
                "{\"error\":\"rate_limit_exceeded\",\"reason\":\"TPM\"}",
                responseBody(exchange)
        );
    }

    @Test
    void redisOutageFailsClosedWith503ForHardCappedTenant() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        TenantContext freeTenant = tenant("FREE", 60, 10_000, true);
        when(rateLimitService.reserve(any(TenantContext.class), anyInt()))
                .thenReturn(Mono.error(new RuntimeException("Redis connection refused")));

        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        MockServerWebExchange exchange = chatExchange(freeTenant, 100L);
        AtomicBoolean downstreamCalled = new AtomicBoolean(false);

        StepVerifier.create(filter.filter(exchange, ex -> {
            downstreamCalled.set(true);
            return Mono.empty();
        })).verifyComplete();

        assertFalse(downstreamCalled.get());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, exchange.getResponse().getHeaders().getContentType());
        assertEquals(
                "{\"error\":\"service_unavailable\",\"message\":\"Rate limiter unavailable\"}",
                responseBody(exchange)
        );
    }

    @Test
    void redisOutageFailsOpenWithLocalCaffeineCapForNonHardCappedTenant() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        TenantContext enterpriseTenant = tenant("ENTERPRISE", 2, 100_000, false);
        when(rateLimitService.reserve(any(TenantContext.class), anyInt()))
                .thenReturn(Mono.error(new RuntimeException("Redis timeout")));

        RateLimitFilter filter = new RateLimitFilter(rateLimitService);
        AtomicInteger forwardedCount = new AtomicInteger(0);
        GatewayFilterChain chain = ex -> {
            forwardedCount.incrementAndGet();
            return Mono.empty();
        };

        MockServerWebExchange first = chatExchange(enterpriseTenant, 80L);
        MockServerWebExchange second = chatExchange(enterpriseTenant, 80L);
        MockServerWebExchange third = chatExchange(enterpriseTenant, 80L);

        StepVerifier.create(filter.filter(first, chain)).verifyComplete();
        StepVerifier.create(filter.filter(second, chain)).verifyComplete();
        StepVerifier.create(filter.filter(third, chain)).verifyComplete();

        assertEquals(2, forwardedCount.get());
        assertNotNull(first.getAttribute(RateLimitFilter.EPOCH_MINUTE_ATTR));
        assertNotNull(first.getAttribute(RateLimitFilter.ESTIMATED_TOKENS_ATTR));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, third.getResponse().getStatusCode());
        assertNotNull(third.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertEquals(
                "{\"error\":\"rate_limit_exceeded\",\"reason\":\"RPM\"}",
                responseBody(third)
        );
    }

    private static MockServerWebExchange chatExchange(TenantContext tenant, long contentLength) {
        MockServerHttpRequest request = MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(contentLength))
                .contentType(MediaType.APPLICATION_JSON)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put(AuthFilter.TENANT_CONTEXT_ATTR, tenant);
        return exchange;
    }

    private static String responseBody(MockServerWebExchange exchange) {
        return exchange.getResponse().getBodyAsString().block();
    }

    private static TenantContext tenant(String tier, int rpmLimit, int tpmLimit, boolean hardCapEnabled) {
        return new TenantContext(
                UUID.randomUUID(),
                tier,
                rpmLimit,
                tpmLimit,
                new BigDecimal("100.0000"),
                hardCapEnabled
        );
    }
}
