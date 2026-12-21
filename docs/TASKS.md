# TokenGate Roadmap

## Phase 1 — Infrastructure & Proxy Skeleton
- [ ] Create `docker-compose.yml` (postgres pg16+pgvector, redis 7.4, kafka 3.7 KRaft, wiremock primary/secondary, prometheus, grafana)
- [ ] Scaffold gateway/ (Java 21+, Gradle Groovy DSL with build.gradle + ./gradlew, Spring Boot 4.2, Spring Cloud 2026.0, spring-cloud-starter-gateway-server-webflux, Actuator + Micrometer 2 Prometheus)
- [ ] Add Liquibase migration for `tenants`, `api_keys`, `semantic_cache`, `usage_events` + seed 2 tenants
- [ ] Implement `AuthFilter` (`X-API-Key` SHA-256 + Caffeine cache) and proxy `/v1/chat/completions` to WireMock using `spring.cloud.gateway.server.webflux.routes`

## Phase 2 — Rate Limits & Guardrails
- [ ] Implement atomic Redis Lua script for RPM + TPM reserve/reconcile (`spring-boot-starter-data-redis-reactive`)
- [ ] Return `429` with `Retry-After` on quota exceed + tiered Redis-outage fallback
- [ ] Implement regex PII redactor (`X-PII-Redacted` header)
- [ ] Add JUnit 5 + Testcontainers tests for Auth, Lua race conditions, and PII masking

## Phase 3 — Semantic Cache & Failover
- [ ] Implement exact-match cache (`prompt_hash`) in Redis
- [ ] Implement `pgvector` HNSW semantic lookup scoped by `tenant_id` + `model_family` (skip if `temperature > 0.3`)
- [ ] Wire Resilience4j (`resilience4j-spring-boot4`) CircuitBreaker + TimeLimiter failover (primary -> secondary WireMock)

## Phase 4 — Async Billing, Observability & Benchmarks
- [ ] Emit `UsageEvent` to Kafka (`acks=all`, `enable.idempotence=true`)
- [ ] Build idempotent batch consumer writing to `usage_events` + `llm-usage-dlq`
- [ ] Expose custom Micrometer metrics and provision Grafana dashboard JSON under `observability/grafana/`
- [ ] Add `loadtest/tokengate.js` (k6 burst + failover + semantic-hit scenarios) and record real benchmark numbers in `README.md`
- [ ] Add .github/workflows/ci.yml (./gradlew test, docker compose config --quiet)