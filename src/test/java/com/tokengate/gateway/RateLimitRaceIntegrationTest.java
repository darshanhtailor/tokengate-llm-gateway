package com.tokengate.gateway;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.tokengate.gateway.filter.AuthFilter;
import com.tokengate.gateway.filter.RateLimitFilter;
import com.tokengate.gateway.filter.TenantContext;
import com.tokengate.gateway.ratelimit.RateLimitService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class RateLimitRaceIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static ReactiveStringRedisTemplate redisTemplate;
    private RateLimitService rateLimitService;
    private RateLimitFilter rateLimitFilter;

    @BeforeAll
    static void setUpRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getFirstMappedPort());
        connectionFactory.afterPropertiesSet();
        redisTemplate = new ReactiveStringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void tearDownRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        redisTemplate.execute(connection -> connection.serverCommands().flushDb()).blockLast();
        rateLimitService = new RateLimitService(redisTemplate);
        rateLimitFilter = new RateLimitFilter(rateLimitService);
    }

    @Test
    void twentyConcurrentRequestsWithRpmLimit5AllowExactly5AndReject15With429() throws InterruptedException {
        int totalRequests = 20;
        int rpmLimit = 5;
        TenantContext tenant = new TenantContext(
                UUID.randomUUID(),
                "FREE",
                rpmLimit,
                1_000_000,
                new BigDecimal("100.0000"),
                true
        );

        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch ready = new CountDownLatch(totalRequests);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(totalRequests);

        Flux.range(0, totalRequests)
                .flatMap(i -> Mono.fromRunnable(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for start latch");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted waiting for start latch", e);
                    }
                })
                        .subscribeOn(Schedulers.boundedElastic())
                        .then(Mono.defer(() -> {
                            MockServerWebExchange exchange = chatExchange(tenant, 64L);
                            return rateLimitFilter.filter(exchange, ex -> {
                                allowed.incrementAndGet();
                                ex.getResponse().setStatusCode(HttpStatus.OK);
                                return Mono.empty();
                            }).doOnSuccess(ignored -> {
                                if (HttpStatus.TOO_MANY_REQUESTS.equals(exchange.getResponse().getStatusCode())) {
                                    rejected.incrementAndGet();
                                    assertNotNull(exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
                                }
                            });
                        }))
                        .doOnError(errors::add)
                        .doFinally(signal -> done.countDown()), totalRequests)
                .subscribe();

        assertTrue(ready.await(10, TimeUnit.SECONDS), "All 20 concurrent workers should be ready");
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS), "All 20 concurrent requests should complete");

        assertTrue(errors.isEmpty(), () -> "Unexpected errors: " + errors);
        assertEquals(rpmLimit, allowed.get(), "Exactly 5 concurrent requests must be allowed");
        assertEquals(totalRequests - rpmLimit, rejected.get(), "Exactly 15 concurrent requests must be rejected with 429");

        long epochMinute = Math.floorDiv(Instant.now().getEpochSecond(), 60L);
        String rpmValue = redisTemplate.opsForValue().get(RateLimitService.rpmKey(tenant.id(), epochMinute)).block();
        assertEquals(String.valueOf(rpmLimit), rpmValue);
    }

    @Test
    void tpmExhaustionBlocksWith429WithoutIncrementingRpm() {
        long epochMinute = Math.floorDiv(Instant.now().getEpochSecond(), 60L);
        TenantContext tenant = new TenantContext(
                UUID.randomUUID(),
                "FREE",
                10,
                100,
                new BigDecimal("100.0000"),
                true
        );

        // First request: 64 bytes -> estimateInputTokens(64) = 16 + 32 = 48 <= 100 TPM
        MockServerWebExchange firstExchange = chatExchange(tenant, 64L);
        StepVerifier.create(rateLimitFilter.filter(firstExchange, ex -> {
            ex.getResponse().setStatusCode(HttpStatus.OK);
            return Mono.empty();
        })).verifyComplete();
        assertEquals(HttpStatus.OK, firstExchange.getResponse().getStatusCode());

        // Second request: 400 bytes -> estimateInputTokens(400) = 100 + 32 = 132 (48 + 132 > 100 TPM)
        MockServerWebExchange secondExchange = chatExchange(tenant, 400L);
        StepVerifier.create(rateLimitFilter.filter(secondExchange, ex ->
                Mono.error(new AssertionError("Downstream chain must not be called on TPM exhaustion"))))
                .verifyComplete();

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, secondExchange.getResponse().getStatusCode());
        assertNotNull(secondExchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        String body = secondExchange.getResponse().getBodyAsString().block();
        assertNotNull(body);
        assertTrue(body.contains("\"reason\":\"TPM\""));

        // RPM counter must still be 1 (blocked TPM reservation did not increment RPM)
        String rpmValue = redisTemplate.opsForValue().get(RateLimitService.rpmKey(tenant.id(), epochMinute)).block();
        assertEquals("1", rpmValue);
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
}
