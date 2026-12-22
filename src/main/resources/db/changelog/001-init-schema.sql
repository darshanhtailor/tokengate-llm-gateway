--liquibase formatted sql

--changeset tokengate:001-enable-pgvector
CREATE EXTENSION IF NOT EXISTS vector;

--changeset tokengate:001-create-tenants
CREATE TABLE tenants (
    id                 UUID PRIMARY KEY,
    name               VARCHAR(255) NOT NULL,
    tier               VARCHAR(32)  NOT NULL,
    rpm_limit          INTEGER      NOT NULL,
    tpm_limit          INTEGER      NOT NULL,
    monthly_budget_usd NUMERIC(12, 4) NOT NULL,
    hard_cap_enabled   BOOLEAN      NOT NULL DEFAULT TRUE
);

--changeset tokengate:001-create-api-keys
CREATE TABLE api_keys (
    id         UUID PRIMARY KEY,
    tenant_id  UUID        NOT NULL REFERENCES tenants (id) ON DELETE CASCADE,
    key_hash   VARCHAR(64) NOT NULL UNIQUE,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_api_keys_tenant_id ON api_keys (tenant_id);

--changeset tokengate:001-create-semantic-cache
CREATE TABLE semantic_cache (
    id            UUID PRIMARY KEY,
    tenant_id     UUID         NOT NULL REFERENCES tenants (id) ON DELETE CASCADE,
    model_family  VARCHAR(128) NOT NULL,
    prompt_hash   VARCHAR(64)  NOT NULL,
    embedding     vector(768)  NOT NULL,
    response_body JSONB        NOT NULL,
    tokens_saved  INTEGER      NOT NULL DEFAULT 0,
    hit_count     INTEGER      NOT NULL DEFAULT 0,
    expires_at    TIMESTAMPTZ  NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_semantic_cache_tenant_model_hash
    ON semantic_cache (tenant_id, model_family, prompt_hash);

CREATE INDEX idx_semantic_cache_embedding_hnsw
    ON semantic_cache USING hnsw (embedding vector_cosine_ops);

--changeset tokengate:001-create-usage-events
CREATE TABLE usage_events (
    request_id        UUID PRIMARY KEY,
    tenant_id         UUID           NOT NULL REFERENCES tenants (id) ON DELETE CASCADE,
    model_used        VARCHAR(128)   NOT NULL,
    cache_status      VARCHAR(32)    NOT NULL,
    prompt_tokens     INTEGER        NOT NULL DEFAULT 0,
    completion_tokens INTEGER        NOT NULL DEFAULT 0,
    cost_usd          NUMERIC(12, 6) NOT NULL DEFAULT 0.0,
    latency_ms        INTEGER        NOT NULL DEFAULT 0,
    pii_redacted      BOOLEAN        NOT NULL DEFAULT FALSE,
    created_at        TIMESTAMPTZ    NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_usage_events_tenant_created_at
    ON usage_events (tenant_id, created_at DESC);
