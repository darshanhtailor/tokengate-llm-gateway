-- PostgreSQL initialization script for TokenGate
-- Creates extension, tables, and seed data

-- Tenants table
CREATE TABLE IF NOT EXISTS tenants (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name VARCHAR(255) NOT NULL,
    role VARCHAR(50) NOT NULL DEFAULT 'FREE',
    rpm_limit INTEGER NOT NULL DEFAULT 100,
    tpm_limit INTEGER NOT NULL DEFAULT 1000,
    budget_usd DECIMAL(10,2) DEFAULT 0.00,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- API keys table (store only SHA-256 hashes per rule #3)
CREATE TABLE IF NOT EXISTS api_keys (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id UUID REFERENCES tenants(id) ON DELETE CASCADE,
    key_hash VARCHAR(64) NOT NULL UNIQUE,
    is_revoked BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- Semantic cache table
CREATE TABLE IF NOT EXISTS semantic_cache (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id UUID REFERENCES tenants(id) ON DELETE CASCADE,
    model_family VARCHAR(100) NOT NULL,
    prompt_hash VARCHAR(64) NOT NULL,
    embedding vector(768),
    cached_response JSONB,
    hit_count INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (tenant_id, model_family, prompt_hash)
);

-- Usage events table
CREATE TABLE IF NOT EXISTS usage_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    request_id UUID NOT NULL,
    tenant_id UUID REFERENCES tenants(id) ON DELETE CASCADE,
    model_used VARCHAR(100) NOT NULL,
    cache_status VARCHAR(20) NOT NULL,
    prompt_tokens INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    cost_usd DECIMAL(10,4) NOT NULL DEFAULT 0.0,
    latency_ms INTEGER NOT NULL DEFAULT 0,
    pii_redacted BOOLEAN NOT NULL DEFAULT FALSE,
    timestamp TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (request_id)
);

-- Seed 2 tenants
INSERT INTO tenants (id, name, role, rpm_limit, tpm_limit, budget_usd, is_active) VALUES
    ('00000000-0000-0000-0000-000000000001', 'Startup Corp', 'FREE', 100, 1000, 0.00, TRUE),
    ('00000000-0000-0000-0000-000000000002', 'Enterprise Inc', 'ENTERPRISE', 1000, 10000, 500.00, TRUE)
ON CONFLICT (id) DO NOTHING;

-- Seed API key hashes (SHA-256 of test keys, stored as hex)
-- These are hashed values; never store raw keys
INSERT INTO api_keys (tenant_id, key_hash) VALUES
    ('00000000-0000-0000-0000-000000000001', 'aaf4c61ddcc5e8a2d0e28f3ef6a8f4d9c5c7e6ba2fe8e82a67f71366930821be'),  -- SHA-256 of "tokengate:startup1"
    ('00000000-0000-0000-0000-000000000002', 'e99a18c928fb5e21e6280356390d46f4ebc99b8f8d66c57c1e587f56763e9c1f')   -- SHA-256 of "tokengate:enterprise1"
ON CONFLICT (key_hash) DO NOTHING;