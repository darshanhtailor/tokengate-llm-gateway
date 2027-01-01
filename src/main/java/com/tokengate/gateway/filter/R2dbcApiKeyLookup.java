package com.tokengate.gateway.filter;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

@Repository
@RequiredArgsConstructor
public class R2dbcApiKeyLookup implements ApiKeyLookup {

    private static final String FIND_ACTIVE_TENANT_SQL = """
            SELECT t.id, t.tier, t.rpm_limit, t.tpm_limit, t.monthly_budget_usd, t.hard_cap_enabled
            FROM api_keys k
            JOIN tenants t ON t.id = k.tenant_id
            WHERE k.key_hash = :keyHash
              AND k.revoked_at IS NULL
            """;

    private final DatabaseClient databaseClient;

    @Override
    public Mono<TenantContext> findActiveTenantByKeyHash(String keyHash) {
        return databaseClient.sql(FIND_ACTIVE_TENANT_SQL)
                .bind("keyHash", keyHash)
                .map((row, metadata) -> new TenantContext(
                        Objects.requireNonNull(row.get("id", UUID.class), "tenant.id must not be null"),
                        Objects.requireNonNull(row.get("tier", String.class), "tenant.tier must not be null"),
                        Objects.requireNonNull(row.get("rpm_limit", Integer.class), "tenant.rpm_limit must not be null"),
                        Objects.requireNonNull(row.get("tpm_limit", Integer.class), "tenant.tpm_limit must not be null"),
                        Objects.requireNonNull(row.get("monthly_budget_usd", BigDecimal.class), "tenant.monthly_budget_usd must not be null"),
                        Objects.requireNonNull(row.get("hard_cap_enabled", Boolean.class), "tenant.hard_cap_enabled must not be null")
                ))
                .one();
    }
}
