package com.tokengate.gateway.ratelimit;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.tokengate.gateway.filter.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Service
@RequiredArgsConstructor
public class RateLimitService {

    public static final int WINDOW_TTL_SECONDS = 120;
    public static final String REASON_OK = "OK";
    public static final String REASON_RPM = "RPM";
    public static final String REASON_TPM = "TPM";

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE_SCRIPT = RedisScript.of(
            new ClassPathResource("redis/rate_limit_reserve.lua"),
            List.class
    );

    private static final RedisScript<Long> RECONCILE_SCRIPT = RedisScript.of(
            new ClassPathResource("redis/rate_limit_reconcile.lua"),
            Long.class
    );

    private final ReactiveStringRedisTemplate redisTemplate;

    public Mono<RateLimitDecision> reserve(TenantContext tenantContext, int estimatedTokens) {
        long epochMinute = Math.floorDiv(Instant.now().getEpochSecond(), 60L);
        return reserve(tenantContext, estimatedTokens, epochMinute);
    }

    Mono<RateLimitDecision> reserve(TenantContext tenantContext, int estimatedTokens, long epochMinute) {
        Objects.requireNonNull(tenantContext, "tenantContext must not be null");
        if (estimatedTokens < 0) {
            return Mono.error(new IllegalArgumentException("estimatedTokens must be >= 0"));
        }

        String rpmKey = rpmKey(tenantContext.id(), epochMinute);
        String tpmKey = tpmKey(tenantContext.id(), epochMinute);

        List<String> args = List.of(
                String.valueOf(tenantContext.rpmLimit()),
                String.valueOf(tenantContext.tpmLimit()),
                String.valueOf(estimatedTokens),
                String.valueOf(WINDOW_TTL_SECONDS)
        );

        return redisTemplate.execute(RESERVE_SCRIPT, List.of(rpmKey, tpmKey), args)
                .next()
                .map(result -> toDecision(result, epochMinute));
    }

    public Mono<Long> reconcile(UUID tenantId, long epochMinute, int estimatedTokens, int actualTokens) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        long delta = (long) actualTokens - estimatedTokens;
        String tpmKey = tpmKey(tenantId, epochMinute);

        List<String> args = List.of(
                String.valueOf(delta),
                String.valueOf(WINDOW_TTL_SECONDS)
        );

        return redisTemplate.execute(RECONCILE_SCRIPT, List.of(tpmKey), args)
                .next();
    }

    public static String rpmKey(UUID tenantId, long epochMinute) {
        return "tg:" + tenantId + ":rpm:" + epochMinute;
    }

    public static String tpmKey(UUID tenantId, long epochMinute) {
        return "tg:" + tenantId + ":tpm:" + epochMinute;
    }

    private static RateLimitDecision toDecision(List<?> result, long epochMinute) {
        if (result.size() < 3) {
            throw new IllegalStateException("Unexpected rate_limit_reserve.lua result: " + result);
        }
        boolean allowed = toLong(result.get(0)) == 1L;
        String reason = String.valueOf(result.get(1));
        long retryAfterSeconds = toLong(result.get(2));
        return new RateLimitDecision(allowed, reason, retryAfterSeconds, epochMinute);
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
