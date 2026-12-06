-- =============================================================================
-- V4__seed_vtex_official_stores.sql
-- Carga inicial idempotente das 7 lojas oficiais publicas (VTEX) da API de Busca
-- =============================================================================

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'SAMSUNG', 'Samsung Brasil', TRUE, 5.00, 92.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'SAMSUNG');

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'MOTOROLA', 'Motorola Brasil', TRUE, 5.00, 92.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'MOTOROLA');

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'ACER', 'Acer Brasil', TRUE, 5.00, 92.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'ACER');

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'ELECTROLUX', 'Electrolux', TRUE, 5.00, 92.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'ELECTROLUX');

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'POLISHOP', 'Polishop', TRUE, 5.00, 88.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'POLISHOP');

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'OSTER', 'Oster', TRUE, 5.00, 88.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'OSTER');

INSERT INTO loja_parceira (id_loja, nome_exibicao, ativa, rate_limit_tps, confianca_base)
SELECT 'PHILCO', 'Philco', TRUE, 5.00, 88.00
WHERE NOT EXISTS (SELECT 1 FROM loja_parceira WHERE id_loja = 'PHILCO');
