--liquibase formatted sql

--changeset tokengate:002-seed-tenants context:dev
-- Dev-only raw test keys (do NOT use in production; only SHA-256 hashes are stored):
--   FREE tier:       tg_dev_free_000000000000000000000000
--   ENTERPRISE tier: tg_dev_enterprise_000000000000000000

INSERT INTO tenants (id, name, tier, rpm_limit, tpm_limit, monthly_budget_usd, hard_cap_enabled)
VALUES
    ('11111111-1111-1111-1111-111111111111', 'Dev Free Tenant', 'FREE', 60, 100000, 10.0000, TRUE),
    ('22222222-2222-2222-2222-222222222222', 'Dev Enterprise Tenant', 'ENTERPRISE', 1000, 5000000, 5000.0000, FALSE)
ON CONFLICT (id) DO NOTHING;

INSERT INTO api_keys (id, tenant_id, key_hash, revoked_at, created_at)
VALUES
    ('aaaa1111-1111-1111-1111-111111111111', '11111111-1111-1111-1111-111111111111', '8ad59c5380342fb1b2ad3a8ced1b24711059ad3c51e8a266070019720283dc9f', NULL, NOW()),
    ('bbbb2222-2222-2222-2222-222222222222', '22222222-2222-2222-2222-222222222222', 'd6d05b5e3b75ece44d448427bcea3f69f6a286e37490671e7c364211a7259eb8', NULL, NOW())
ON CONFLICT (id) DO NOTHING;
