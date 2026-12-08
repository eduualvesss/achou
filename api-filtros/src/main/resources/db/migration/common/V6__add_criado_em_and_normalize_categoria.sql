-- =============================================================================
-- V6__add_criado_em_and_normalize_categoria.sql
-- Adiciona criado_em para distinguir ofertas NOVAS vs ATUALIZADAS (RF1),
-- normaliza categoria_canonica para a taxonomia oficial de 13 slugs (RF6)
-- e cria indices portaveis para ordenacao e filtro por categoria.
-- Compativel com PostgreSQL 16+ e H2 (MODE=PostgreSQL).
-- =============================================================================

ALTER TABLE oferta_externa ADD COLUMN IF NOT EXISTS criado_em TIMESTAMP WITH TIME ZONE;

UPDATE oferta_externa
SET criado_em = COALESCE(coletado_em, atualizado_em, CURRENT_TIMESTAMP)
WHERE criado_em IS NULL;

ALTER TABLE oferta_externa ALTER COLUMN criado_em SET DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE oferta_externa ALTER COLUMN criado_em SET NOT NULL;

UPDATE oferta_externa
SET categoria_canonica = CASE LOWER(TRIM(COALESCE(categoria_canonica, '')))
    WHEN 'tecnologia' THEN 'tecnologia'
    WHEN 'eletronicos' THEN 'tecnologia'
    WHEN 'eletrônicos' THEN 'tecnologia'
    WHEN 'informatica' THEN 'informatica'
    WHEN 'informática' THEN 'informatica'
    WHEN 'hardware' THEN 'informatica'
    WHEN 'computadores' THEN 'computadores'
    WHEN 'notebooks' THEN 'computadores'
    WHEN 'celulares-e-smartphones' THEN 'celulares-e-smartphones'
    WHEN 'celulares_e_smartphones' THEN 'celulares-e-smartphones'
    WHEN 'celulares' THEN 'celulares-e-smartphones'
    WHEN 'smartphones' THEN 'celulares-e-smartphones'
    WHEN 'games' THEN 'games'
    WHEN 'eletrodomesticos' THEN 'eletrodomesticos'
    WHEN 'eletrodomésticos' THEN 'eletrodomesticos'
    WHEN 'eletroportateis' THEN 'eletrodomesticos'
    WHEN 'eletroportáteis' THEN 'eletrodomesticos'
    WHEN 'casa-e-decoracao' THEN 'casa-e-decoracao'
    WHEN 'casa_e_decoracao' THEN 'casa-e-decoracao'
    WHEN 'casa' THEN 'casa-e-decoracao'
    WHEN 'moveis' THEN 'casa-e-decoracao'
    WHEN 'móveis' THEN 'casa-e-decoracao'
    WHEN 'audio-e-video' THEN 'audio-e-video'
    WHEN 'audio_e_video' THEN 'audio-e-video'
    WHEN 'audio' THEN 'audio-e-video'
    WHEN 'áudio' THEN 'audio-e-video'
    WHEN 'tv_e_video' THEN 'audio-e-video'
    WHEN 'tv e video' THEN 'audio-e-video'
    WHEN 'tv e vídeo' THEN 'audio-e-video'
    WHEN 'moda' THEN 'moda'
    WHEN 'calcados' THEN 'moda'
    WHEN 'calçados' THEN 'moda'
    WHEN 'beleza' THEN 'beleza'
    WHEN 'beleza_e_perfumaria' THEN 'beleza'
    WHEN 'saude' THEN 'beleza'
    WHEN 'saúde' THEN 'beleza'
    WHEN 'esporte-e-lazer' THEN 'esporte-e-lazer'
    WHEN 'esporte_e_lazer' THEN 'esporte-e-lazer'
    WHEN 'esportes' THEN 'esporte-e-lazer'
    WHEN 'ferramentas' THEN 'ferramentas'
    ELSE 'outros'
END
WHERE categoria_canonica IS NULL
   OR categoria_canonica NOT IN (
       'tecnologia', 'informatica', 'computadores', 'celulares-e-smartphones',
       'games', 'eletrodomesticos', 'casa-e-decoracao', 'audio-e-video',
       'moda', 'beleza', 'esporte-e-lazer', 'ferramentas', 'outros'
   );

CREATE INDEX IF NOT EXISTS idx_oferta_status_atualizado
    ON oferta_externa (status_filtro, em_estoque, atualizado_em DESC, score_qualidade DESC);

CREATE INDEX IF NOT EXISTS idx_oferta_categoria_canonica
    ON oferta_externa (categoria_canonica);
