-- The HNSW index finds the nearest chunks across all tenants and filters by tenant afterwards.
-- When another tenant's chunks were closer to the question, a tenant could get no results at all.
-- Search now compares every chunk of one tenant, found through idx_chunks_tenant_id.
DROP INDEX IF EXISTS ingestion.idx_chunks_embedding;
