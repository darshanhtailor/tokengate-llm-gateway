package com.tokengate.gateway.filter;

import java.math.BigDecimal;
import java.util.UUID;

public record TenantContext(
        UUID id,
        String tier,
        int rpmLimit,
        int tpmLimit,
        BigDecimal monthlyBudgetUsd,
        boolean hardCapEnabled
) {
}
