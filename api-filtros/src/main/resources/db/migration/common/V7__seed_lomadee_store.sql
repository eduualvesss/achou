-- =============================================================================
-- V7__seed_lomadee_store.sql
-- Seed idempotente do provedor agregado Lomadee (compativel com PostgreSQL e H2)
-- =============================================================================

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'LOMADEE', 'Lomadee', TRUE, 1.00, 86.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'LOMADEE');
