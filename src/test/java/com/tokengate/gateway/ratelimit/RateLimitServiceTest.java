package com.tokengate.gateway.ratelimit;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.tokengate.gateway.filter.TenantContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class RateLimitServiceTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-01-01T12:00:30Z");
    private static final long FIXED_EPOCH_MINUTE = Math.floorDiv(FIXED_INSTANT.getEpochSecond(), 60L);

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static ReactiveStringRedisTemplate redisTemplate;
    private RateLimitService rateLimitService;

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
        redisTemplate.execute(connection -> connection.serverCommands().flushDb())
                .blockLast();
        rateLimitService = new RateLimitService(redisTemplate);
    }

    @Test
    void normalAllowReservesBothRpmAndTpmWithTtl() {
        TenantContext tenant = tenant(60, 10_000);
        String rpmKey = RateLimitService.rpmKey(tenant.id(), FIXED_EPOCH_MINUTE);
        String tpmKey = RateLimitService.tpmKey(tenant.id(), FIXED_EPOCH_MINUTE);

        StepVerifier.create(rateLimitService.reserve(tenant, 250, FIXED_EPOCH_MINUTE))
                .assertNext(decision -> {
                    assertTrue(decision.allowed());
                    assertEquals(RateLimitService.REASON_OK, decision.reason());
                    assertEquals(0L, decision.retryAfterSeconds());
                    assertEquals(FIXED_EPOCH_MINUTE, decision.epochMinute());
                })
                .verifyComplete();

        assertEquals("1", redisTemplate.opsForValue().get(rpmKey).block());
        assertEquals("250", redisTemplate.opsForValue().get(tpmKey).block());
        assertValidTtl(rpmKey);
        assertValidTtl(tpmKey);
    }

    @Test
    void rpmLimitBlockDoesNotIncrementTpm() {
        TenantContext tenant = tenant(1, 10_000);
        String rpmKey = RateLimitService.rpmKey(tenant.id(), FIXED_EPOCH_MINUTE);
        String tpmKey = RateLimitService.tpmKey(tenant.id(), FIXED_EPOCH_MINUTE);

        StepVerifier.create(rateLimitService.reserve(tenant, 100, FIXED_EPOCH_MINUTE))
                .assertNext(decision -> assertTrue(decision.allowed()))
                .verifyComplete();

        StepVerifier.create(rateLimitService.reserve(tenant, 300, FIXED_EPOCH_MINUTE))
                .assertNext(decision -> {
                    assertFalse(decision.allowed());
                    assertEquals(RateLimitService.REASON_RPM, decision.reason());
                    assertTrue(decision.retryAfterSeconds() >= 1 && decision.retryAfterSeconds() <= 60);
                    assertEquals(FIXED_EPOCH_MINUTE, decision.epochMinute());
                })
                .verifyComplete();

        assertEquals("1", redisTemplate.opsForValue().get(rpmKey).block());
        assertEquals("100", redisTemplate.opsForValue().get(tpmKey).block());
    }

    @Test
    void tpmLimitBlockDoesNotIncrementRpm() {
        TenantContext tenant = tenant(10, 500);
        String rpmKey = RateLimitService.rpmKey(tenant.id(), FIXED_EPOCH_MINUTE);
        String tpmKey = RateLimitService.tpmKey(tenant.id(), FIXED_EPOCH_MINUTE);

        StepVerifier.create(rateLimitService.reserve(tenant, 300, FIXED_EPOCH_MINUTE))
                .assertNext(decision -> assertTrue(decision.allowed()))
                .verifyComplete();

        StepVerifier.create(rateLimitService.reserve(tenant, 250, FIXED_EPOCH_MINUTE))
                .assertNext(decision -> {
                    assertFalse(decision.allowed());
                    assertEquals(RateLimitService.REASON_TPM, decision.reason());
                    assertTrue(decision.retryAfterSeconds() >= 1 && decision.retryAfterSeconds() <= 60);
                    assertEquals(FIXED_EPOCH_MINUTE, decision.epochMinute());
                })
                .verifyComplete();

        assertEquals("1", redisTemplate.opsForValue().get(rpmKey).block());
        assertEquals("300", redisTemplate.opsForValue().get(tpmKey).block());
    }

    @Test
    void reconcileAppliesPositiveAndNegativeDeltaFloorsAtZeroAndKeepsTtl() {
        TenantContext tenant = tenant(60, 10_000);
        String tpmKey = RateLimitService.tpmKey(tenant.id(), FIXED_EPOCH_MINUTE);

        StepVerifier.create(rateLimitService.reserve(tenant, 200, FIXED_EPOCH_MINUTE))
                .assertNext(decision -> assertTrue(decision.allowed()))
                .verifyComplete();

        // Positive delta: actual (350) > estimated (200) -> +150 => 350
        StepVerifier.create(rateLimitService.reconcile(tenant.id(), FIXED_EPOCH_MINUTE, 200, 350))
                .expectNext(350L)
                .verifyComplete();
        assertEquals("350", redisTemplate.opsForValue().get(tpmKey).block());
        assertValidTtl(tpmKey);

        // Negative delta: actual (120) < estimated (350) -> -230 => 120
        StepVerifier.create(rateLimitService.reconcile(tenant.id(), FIXED_EPOCH_MINUTE, 350, 120))
                .expectNext(120L)
                .verifyComplete();
        assertEquals("120", redisTemplate.opsForValue().get(tpmKey).block());
        assertValidTtl(tpmKey);

        // Over-refund floors at 0 and still preserves TTL
        StepVerifier.create(rateLimitService.reconcile(tenant.id(), FIXED_EPOCH_MINUTE, 500, 0))
                .expectNext(0L)
                .verifyComplete();
        assertEquals("0", redisTemplate.opsForValue().get(tpmKey).block());
        assertValidTtl(tpmKey);
    }

    @Test
    void reconcileMissingKeyBehavior() {
        UUID tenantId = UUID.randomUUID();
        String tpmKey = RateLimitService.tpmKey(tenantId, FIXED_EPOCH_MINUTE);

        StepVerifier.create(rateLimitService.reconcile(tenantId, FIXED_EPOCH_MINUTE, 100, 20))
                .expectNext(0L)
                .verifyComplete();
        assertEquals(Boolean.FALSE, redisTemplate.hasKey(tpmKey).block());

        StepVerifier.create(rateLimitService.reconcile(tenantId, FIXED_EPOCH_MINUTE, 0, 75))
                .expectNext(75L)
                .verifyComplete();
        assertEquals("75", redisTemplate.opsForValue().get(tpmKey).block());
        assertValidTtl(tpmKey);
    }

    @Test
    void negativeEstimatedTokensIsRejected() {
        TenantContext tenant = tenant(60, 10_000);

        StepVerifier.create(rateLimitService.reserve(tenant, -1))
                .expectError(IllegalArgumentException.class)
                .verify();
    }

    private void assertValidTtl(String key) {
        Duration ttl = redisTemplate.getExpire(key).block();
        assertNotNull(ttl);
        long seconds = ttl.getSeconds();
        assertTrue(seconds > 0 && seconds <= RateLimitService.WINDOW_TTL_SECONDS,
                "Expected TTL in (0, 120] for key " + key + " but was " + seconds);
    }

    private static TenantContext tenant(int rpmLimit, int tpmLimit) {
        return new TenantContext(
                UUID.randomUUID(),
                "FREE",
                rpmLimit,
                tpmLimit,
                new BigDecimal("10.0000"),
                true
        );
    }
}
