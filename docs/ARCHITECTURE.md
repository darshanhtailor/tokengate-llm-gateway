# TokenGate Architecture

## Request Flow
Client -> Spring Cloud Gateway (WebFlux / Netty)
  1. AuthFilter: hash X-API-Key (SHA-256) -> Caffeine cache -> Postgres fallback -> resolve tenant_id & limits
  2. RateLimitFilter: atomic Redis Lua check (RPM + TPM reserve) -> 429 + Retry-After if exceeded
  3. GuardrailFilter: regex PII redaction (email, phone, card, API key) before upstream call
  4. CacheFilter:
     - Exact match: Redis prompt_hash (tenant_id + model_family + normalized_prompt)
     - Semantic match: pgvector cosine similarity >= 0.92 (only when temperature <= 0.3)
     - Hit returns immediately with X-Cache: EXACT-HIT | SEMANTIC-HIT
  5. RouterFilter: Resilience4j CircuitBreaker + TimeLimiter -> Primary LLM (or WireMock) -> Secondary fallback
  6. UsageEmitter: reconcile actual tokens in Redis, record Micrometer metrics, publish UsageEvent to Kafka (llm-usage-events)

## Async Path
Kafka (llm-usage-events) -> Batch Consumer -> PostgreSQL usage_events (idempotent ON CONFLICT DO NOTHING)
  -> update daily_tenant_spend
  -> write new embeddings to semantic_cache

## Observability Path
gateway (/actuator/prometheus) -> Prometheus (scrape 5s) -> Grafana provisioned dashboard
  - Tracks RPS, p50/p95/p99 latency, cache hit rate, 429 rejections, tokens saved, circuit-breaker state, PII redactions

## Failure Policy
- Redis down: fail closed for FREE / hard-capped tenants; fail open with local Caffeine limit for ENTERPRISE.
- Primary LLM down/slow: Resilience4j trips -> auto-route to secondary provider (X-Cache: FALLBACK).
- Kafka consumer replay: deduplicated by UNIQUE(request_id).