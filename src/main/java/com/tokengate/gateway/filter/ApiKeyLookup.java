package com.tokengate.gateway.filter;

import reactor.core.publisher.Mono;

@FunctionalInterface
public interface ApiKeyLookup {

    Mono<TenantContext> findActiveTenantByKeyHash(String keyHash);
}
