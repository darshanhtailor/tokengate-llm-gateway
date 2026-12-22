package com.tokengate.gateway.filter;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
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

class AuthFilterTest {

    private static final String TEST_RAW_KEY = "tg_dev_free_000000000000000000000000";
    private static final String TEST_KEY_HASH =
            "8ad59c5380342fb1b2ad3a8ced1b24711059ad3c51e8a266070019720283dc9f";
    private static final TenantContext SAMPLE_TENANT = new TenantContext(
            UUID.fromString("11111111-1111-1111-1111-111111111111"),
            "FREE",
            60,
            100_000,
            new BigDecimal("10.0000"),
            true
    );

    @Test
    void missingApiKeyReturns401JsonAndDoesNotInvokeChain() {
        AtomicInteger dbCalls = new AtomicInteger();
        AuthFilter filter = new AuthFilter(hash -> {
            dbCalls.incrementAndGet();
            return Mono.empty();
        });

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH).build()
        );
        AtomicInteger chainCalls = new AtomicInteger();
        GatewayFilterChain chain = ex -> {
            chainCalls.incrementAndGet();
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain))
                .verifyComplete();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, exchange.getResponse().getHeaders().getContentType());
        assertNotNull(exchange.getResponse().getHeaders().getFirst(AuthFilter.REQUEST_ID_HEADER));
        assertEquals(0, dbCalls.get());
        assertEquals(0, chainCalls.get());
        String body = exchange.getResponse().getBodyAsString().block();
        assertNotNull(body);
        assertTrue(body.contains("unauthorized"));
    }

    @Test
    void invalidOrRevokedApiKeyReturns401Json() {
        AtomicInteger dbCalls = new AtomicInteger();
        AuthFilter filter = new AuthFilter(hash -> {
            dbCalls.incrementAndGet();
            return Mono.empty();
        });

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, "tg_revoked_key")
                        .build()
        );
        AtomicInteger chainCalls = new AtomicInteger();
        GatewayFilterChain chain = ex -> {
            chainCalls.incrementAndGet();
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain))
                .verifyComplete();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        assertEquals(MediaType.APPLICATION_JSON, exchange.getResponse().getHeaders().getContentType());
        assertEquals(1, dbCalls.get());
        assertEquals(0, chainCalls.get());
        String body = exchange.getResponse().getBodyAsString().block();
        assertNotNull(body);
        assertFalse(body.contains("tg_revoked_key"));
    }

    @Test
    void validApiKeySetsTenantContextAndRequestIdAndUsesCaffeineCache() {
        AtomicInteger dbCalls = new AtomicInteger();
        AuthFilter filter = new AuthFilter(hash -> {
            dbCalls.incrementAndGet();
            assertEquals(TEST_KEY_HASH, hash);
            return Mono.just(SAMPLE_TENANT);
        });

        // First call: cache miss -> DB lookup, generates X-Request-Id
        MockServerWebExchange firstExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, TEST_RAW_KEY)
                        .build()
        );
        GatewayFilterChain firstChain = ex -> {
            assertEquals(SAMPLE_TENANT, ex.getAttribute(AuthFilter.TENANT_CONTEXT_ATTR));
            String reqId = ex.getAttribute(AuthFilter.REQUEST_ID_ATTR);
            assertNotNull(reqId);
            assertEquals(reqId, ex.getRequest().getHeaders().getFirst(AuthFilter.REQUEST_ID_HEADER));
            assertEquals(reqId, ex.getResponse().getHeaders().getFirst(AuthFilter.REQUEST_ID_HEADER));
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(firstExchange, firstChain))
                .verifyComplete();

        // Second call: cache hit -> no additional DB lookup, echoes caller X-Request-Id
        MockServerWebExchange secondExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post(AuthFilter.TARGET_PATH)
                        .header(AuthFilter.API_KEY_HEADER, TEST_RAW_KEY)
                        .header(AuthFilter.REQUEST_ID_HEADER, "req-12345")
                        .build()
        );
        GatewayFilterChain secondChain = ex -> {
            assertEquals(SAMPLE_TENANT, ex.getAttribute(AuthFilter.TENANT_CONTEXT_ATTR));
            assertEquals("req-12345", ex.getResponse().getHeaders().getFirst(AuthFilter.REQUEST_ID_HEADER));
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(secondExchange, secondChain))
                .verifyComplete();

        assertEquals(1, dbCalls.get());
    }

    @Test
    void nonTargetPathBypassesAuthFilter() {
        AtomicInteger dbCalls = new AtomicInteger();
        AuthFilter filter = new AuthFilter(hash -> {
            dbCalls.incrementAndGet();
            return Mono.empty();
        });

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health").build()
        );
        AtomicInteger chainCalls = new AtomicInteger();
        GatewayFilterChain chain = ex -> {
            chainCalls.incrementAndGet();
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain))
                .verifyComplete();

        assertEquals(0, dbCalls.get());
        assertEquals(1, chainCalls.get());
    }
}
