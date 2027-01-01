package com.tokengate.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor
public class AuthFilter implements GlobalFilter, Ordered {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String TENANT_CONTEXT_ATTR = "tokengate.tenantContext";
    public static final String REQUEST_ID_ATTR = "tokengate.requestId";
    public static final String TARGET_PATH = "/v1/chat/completions";
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    private static final Duration CACHE_TTL = Duration.ofSeconds(60);
    private static final long CACHE_MAX_SIZE = 10_000L;
    private static final byte[] UNAUTHORIZED_BODY =
            "{\"error\":\"unauthorized\",\"message\":\"Missing or invalid API key\"}"
                    .getBytes(StandardCharsets.UTF_8);

    private final ApiKeyLookup apiKeyLookup;
    private final Cache<String, TenantContext> tenantCache = Caffeine.newBuilder()
            .expireAfterWrite(CACHE_TTL)
            .maximumSize(CACHE_MAX_SIZE)
            .build();

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!TARGET_PATH.equals(exchange.getRequest().getPath().value())) {
            return chain.filter(exchange);
        }

        String requestId = resolveRequestId(exchange.getRequest());
        exchange.getAttributes().put(REQUEST_ID_ATTR, requestId);
        exchange.getResponse().getHeaders().set(REQUEST_ID_HEADER, requestId);

        String apiKey = exchange.getRequest().getHeaders().getFirst(API_KEY_HEADER);
        if (apiKey == null || apiKey.isBlank()) {
            log.debug("Rejected request {} with missing or blank {}", requestId, API_KEY_HEADER);
            return writeUnauthorized(exchange.getResponse());
        }

        String keyHash = sha256Hex(apiKey);
        return resolveTenant(keyHash)
                .switchIfEmpty(Mono.defer(() -> {
                    log.debug("Rejected request {} with invalid or revoked API key", requestId);
                    return writeUnauthorized(exchange.getResponse()).then(Mono.empty());
                }))
                .flatMap(tenant -> {
                    exchange.getAttributes().put(TENANT_CONTEXT_ATTR, tenant);
                    ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                            .header(REQUEST_ID_HEADER, requestId)
                            .build();
                    return chain.filter(exchange.mutate().request(mutatedRequest).build());
                });
    }

    private Mono<TenantContext> resolveTenant(String keyHash) {
        TenantContext cached = tenantCache.getIfPresent(keyHash);
        if (cached != null) {
            return Mono.just(cached);
        }
        return Mono.defer(() -> apiKeyLookup.findActiveTenantByKeyHash(keyHash))
                .doOnNext(tenant -> tenantCache.put(keyHash, tenant));
    }

    private static String resolveRequestId(ServerHttpRequest request) {
        @Nullable String existing = request.getHeaders().getFirst(REQUEST_ID_HEADER);
        if (existing != null && !existing.isBlank()) {
            return existing;
        }
        return UUID.randomUUID().toString();
    }

    private static Mono<Void> writeUnauthorized(ServerHttpResponse response) {
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = response.bufferFactory().wrap(UNAUTHORIZED_BODY);
        return response.writeWith(Mono.just(buffer));
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }
    }
}
