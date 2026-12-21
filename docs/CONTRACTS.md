# TokenGate Contracts

## HTTP API
### POST /v1/chat/completions
- Required header: `X-API-Key: tg_...`
- Optional header: `X-Request-Id: <uuid>` (generated if omitted)
- Response headers: `X-Request-Id`, `X-Cache` (`EXACT-HIT` | `SEMANTIC-HIT` | `MISS` | `FALLBACK`), `X-PII-Redacted` (`true` | `false`)
- Errors:
  - `401 Unauthorized` — missing/invalid/revoked API key
  - `429 Too Many Requests` — RPM/TPM/budget exceeded (`Retry-After` header required)
  - `502 Bad Gateway` — all upstream providers failed

### GET /api/v1/tenants/{id}/usage
- Returns spend, request count, cache hit rate, tokens saved, and PII redaction count.

### GET /actuator/prometheus
- Exposes Micrometer metrics:
  - `tokengate_requests_total{tenant,cache_status,status}`
  - `tokengate_tokens_saved_total{tenant,cache_status}`
  - `tokengate_pii_redactions_total{tenant}`
  - `tokengate_upstream_latency_seconds{provider}`

## Redis Keys
- `tg:{tenantId}:rpm:{epochMinute}` (TTL 120s)
- `tg:{tenantId}:tpm:{epochMinute}` (TTL 120s)
- `tg:exact:{tenantId}:{modelFamily}:{promptHash}` (TTL 3600s)

## Kafka Topic: `llm-usage-events` (DLQ: `llm-usage-dlq`)
```json
{
  "requestId": "uuid",
  "tenantId": "uuid",
  "modelUsed": "string",
  "cacheStatus": "EXACT_HIT | SEMANTIC_HIT | MISS | FALLBACK",
  "promptTokens": 0,
  "completionTokens": 0,
  "costUsd": 0.0,
  "latencyMs": 0,
  "piiRedacted": false,
  "timestamp": "ISO-8601"
}