# TokenGate — Agent Instructions

Multi-tenant reactive LLM API gateway (`Java 21+`, `Spring Boot 4.2` + `Spring Cloud 2026.0`, `Spring Cloud Gateway Server WebFlux`, `Redis 7` + Lua, `PostgreSQL 16` + `pgvector`, `Kafka 3.7`, `Prometheus` + `Grafana`, `k6`).

## Source of Truth
- Read `docs/ARCHITECTURE.md` before designing or changing request flow.
- Read `docs/CONTRACTS.md` before editing endpoints, headers, metrics, DB schema, Redis keys, or Kafka payloads.
- Track progress in `docs/TASKS.md` and check off items only after verification passes.

## Spring Boot 4 / Spring Cloud 2026.0 Rules (Do Not Use Boot 3 APIs)
- Pair **Spring Boot `4.2.0`** with **Spring Cloud `2026.0.0`** (or Boot `4.0.x`/`4.1.x` with Cloud `2025.1.x`). Do not mix incompatible trains.
- Use `spring-cloud-starter-gateway-server-webflux` (never the removed `spring-cloud-starter-gateway` or `spring-boot-starter-webmvc`).
- Route properties MUST use the prefix `spring.cloud.gateway.server.webflux.routes` (never `spring.cloud.gateway.routes`).
- Use `resilience4j-spring-boot4` (never `resilience4j-spring-boot3`).
- **Jackson 3** is default—do not assume Jackson 2 `ObjectMapper` APIs or `@JsonComponent`.
- Use modular Boot 4 starters and companion `-test` starters (e.g., `spring-boot-starter-data-redis-reactive`, `spring-boot-starter-data-r2dbc`).
- **JUnit 5 only** (`junit-vintage-engine` is removed) and **JSpecify** (`org.jspecify.annotations`) for nullability.

## Commands
- Stack check: `docker compose config --quiet`
- Start infra: `docker compose up -d`
- Backend test: `./gradlew test`
- Backend build: `./gradlew bootJar`
- Load test: `k6 run loadtest/tokengate.js`

## Non-Negotiable Rules
1. Never block Netty event-loop threads in `src/`. Use R2DBC or offload JDBC/`pgvector` work to `Schedulers.boundedElastic()`.
2. Every cache lookup, rate-limit key, and DB query MUST be scoped by `tenant_id`.
3. Never log or commit raw API keys or unredacted PII. Store only SHA-256 key hashes.
4. Keep edits minimal and scoped to the current task in `docs/TASKS.md`. Do not add unrequested abstractions.
5. For src/ changes, verify with ./gradlew test. For docker-compose.yml or observability changes, verify with docker compose config --quiet.
6. Base package: `com.tokengate.gateway` (Gradle Groovy DSL: `build.gradle`, never `pom.xml`).

## Subagent Routing Notes
- `scout`: locate files, symbols, configs, and call sites before editing.
- `coder`: implement scoped changes matching `docs/CONTRACTS.md` and Spring Boot 4 rules above.
- `reviewer`: audit diffs for Boot 3 regressions, tenant leaks, Redis race conditions, blocking calls in WebFlux, and secret exposure.
- `architect`: resolve Lua atomicity, failover policy, cache-key collisions, or WebFlux threading bugs.