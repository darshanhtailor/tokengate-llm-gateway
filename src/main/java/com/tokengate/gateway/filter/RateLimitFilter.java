package com.tokengate.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tokengate.gateway.ratelimit.RateLimitDecision;
import com.tokengate.gateway.ratelimit.RateLimitService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor
public class RateLimitFilter implements GlobalFilter, Ordered {

    public static final int ORDER = AuthFilter.ORDER + 1;
    public static final String EPOCH_MINUTE_ATTR = "tokengate.rateLimit.epochMinute";
    public static final String ESTIMATED_TOKENS_ATTR = "tokengate.rateLimit.estimatedTokens";

    static final int MIN_ESTIMATED_TOKENS = 16;
    static final int TOKEN_BUFFER = 32;
    static final int DEFAULT_ESTIMATED_TOKENS = 256;

    private static final Duration LOCAL_CACHE_TTL = Duration.ofSeconds(120);
    private static final long LOCAL_CACHE_MAX_SIZE = 10_000L;
    private static final byte[] UNAUTHORIZED_BODY =
            "{\"error\":\"unauthorized\",\"message\":\"Missing tenant context\"}"
                    .getBytes(StandardCharsets.UTF_8);
    private static final byte[] SERVICE_UNAVAILABLE_BODY =
            "{\"error\":\"service_unavailable\",\"message\":\"Rate limiter unavailable\"}"
                    .getBytes(StandardCharsets.UTF_8);

    private final RateLimitService rateLimitService;
    private final Cache<String, AtomicInteger> localRpmCache = Caffeine.newBuilder()
            .expireAfterWrite(LOCAL_CACHE_TTL)
            .maximumSize(LOCAL_CACHE_MAX_SIZE)
            .build();

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!AuthFilter.TARGET_PATH.equals(exchange.getRequest().getPath().value())) {
            return chain.filter(exchange);
        }

        @Nullable TenantContext tenant = exchange.getAttribute(AuthFilter.TENANT_CONTEXT_ATTR);
        if (tenant == null) {
            log.warn("Missing {} for request to {}", AuthFilter.TENANT_CONTEXT_ATTR, AuthFilter.TARGET_PATH);
            return writeJson(exchange.getResponse(), HttpStatus.UNAUTHORIZED, UNAUTHORIZED_BODY);
        }

        int estimatedTokens = estimateInputTokens(exchange.getRequest().getHeaders().getContentLength());

        return Mono.defer(() -> rateLimitService.reserve(tenant, estimatedTokens))
                .flatMap(decision -> handleDecision(exchange, chain, decision, estimatedTokens))
                .onErrorResume(ex -> handleRedisOutage(exchange, chain, tenant, estimatedTokens, ex));
    }

    private Mono<Void> handleDecision(
            ServerWebExchange exchange,
            GatewayFilterChain chain,
            RateLimitDecision decision,
            int estimatedTokens
    ) {
        if (!decision.allowed()) {
            long retryAfterSeconds = Math.max(1L, decision.retryAfterSeconds());
            return writeTooManyRequests(exchange.getResponse(), decision.reason(), retryAfterSeconds);
        }

        exchange.getAttributes().put(EPOCH_MINUTE_ATTR, decision.epochMinute());
        exchange.getAttributes().put(ESTIMATED_TOKENS_ATTR, estimatedTokens);
        return chain.filter(exchange);
    }

    private Mono<Void> handleRedisOutage(
            ServerWebExchange exchange,
            GatewayFilterChain chain,
            TenantContext tenant,
            int estimatedTokens,
            Throwable ex
    ) {
        if (tenant.hardCapEnabled()) {
            log.warn("Redis rate-limiter unavailable for hard-capped tenant {} (tier={}): failing closed ({})",
                    tenant.id(), tenant.tier(), ex.getMessage());
            return writeJson(exchange.getResponse(), HttpStatus.SERVICE_UNAVAILABLE, SERVICE_UNAVAILABLE_BODY);
        }

        long epochSecond = Instant.now().getEpochSecond();
        long epochMinute = Math.floorDiv(epochSecond, 60L);
        String localKey = tenant.id() + ":" + epochMinute;
        AtomicInteger counter = localRpmCache.get(localKey, k -> new AtomicInteger(0));
        int currentCount = counter.incrementAndGet();

        if (currentCount > tenant.rpmLimit()) {
            long retryAfterSeconds = Math.max(1L, 60L - Math.floorMod(epochSecond, 60L));
            log.warn("Redis rate-limiter unavailable; local Caffeine RPM cap exceeded for tenant {} (count={}, limit={})",
                    tenant.id(), currentCount, tenant.rpmLimit());
            return writeTooManyRequests(exchange.getResponse(), RateLimitService.REASON_RPM, retryAfterSeconds);
        }

        log.warn("Redis rate-limiter unavailable for tenant {} (tier={}): failing open with local RPM cap ({}/{})",
                tenant.id(), tenant.tier(), currentCount, tenant.rpmLimit());
        exchange.getAttributes().put(EPOCH_MINUTE_ATTR, epochMinute);
        exchange.getAttributes().put(ESTIMATED_TOKENS_ATTR, estimatedTokens);
        return chain.filter(exchange);
    }

    static int estimateInputTokens(long contentLength) {
        if (contentLength <= 0) {
            return DEFAULT_ESTIMATED_TOKENS;
        }
        long approxTokens = (contentLength + 3L) / 4L;
        long withBuffer = approxTokens + TOKEN_BUFFER;
        if (withBuffer > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.max(MIN_ESTIMATED_TOKENS, withBuffer);
    }

    private static Mono<Void> writeTooManyRequests(
            ServerHttpResponse response,
            String reason,
            long retryAfterSeconds
    ) {
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        String safeReason = RateLimitService.REASON_TPM.equals(reason)
                ? RateLimitService.REASON_TPM
                : RateLimitService.REASON_RPM;
        byte[] body = ("{\"error\":\"rate_limit_exceeded\",\"reason\":\"" + safeReason + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        return writeJson(response, HttpStatus.TOO_MANY_REQUESTS, body);
    }

    private static Mono<Void> writeJson(ServerHttpResponse response, HttpStatus status, byte[] body) {
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }
}
