-- H5/P-01 + Performance Indexes: ativa RLS em todas as tabelas publicas no PostgreSQL/Supabase,
-- revoga acesso direto de anon/authenticated via PostgREST e adiciona indices nas FKs sem indice.
-- Nota: acho_app (owner das tabelas) continua operando normalmente sem FORCE ROW LEVEL SECURITY.
-- Rollback manual: ALTER TABLE public.<tabela> DISABLE ROW LEVEL SECURITY;

DO $$
DECLARE
    tbl text;
    app_tables text[] := ARRAY[
        'loja_parceira',
        'oferta_externa',
        'historico_preco_oferta',
        'lote_avaliacao_filtro',
        'item_avaliacao_filtro',
        'produto',
        'produto_fisico',
        'produto_digital',
        'estoque',
        'catalogo',
        'catalogo_produto',
        'promocao',
        'desconto_percentual',
        'desconto_quantidade',
        'cupom_promocional',
        'flyway_schema_history_filtros'
    ];
BEGIN
    FOREACH tbl IN ARRAY app_tables LOOP
        IF EXISTS (
            SELECT 1
            FROM pg_tables
            WHERE schemaname = 'public' AND tablename = tbl
        ) THEN
            EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', tbl);
            IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
                EXECUTE format('REVOKE ALL ON TABLE public.%I FROM anon', tbl);
            END IF;
            IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
                EXECUTE format('REVOKE ALL ON TABLE public.%I FROM authenticated', tbl);
            END IF;
            EXECUTE format('REVOKE ALL ON TABLE public.%I FROM PUBLIC', tbl);
        END IF;
    END LOOP;
END $$;

-- Garante privilegios revogados em sequences publicas para anon/authenticated
DO $$
DECLARE
    seq text;
BEGIN
    FOR seq IN
        SELECT sequence_name
        FROM information_schema.sequences
        WHERE sequence_schema = 'public'
    LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
            EXECUTE format('REVOKE ALL ON SEQUENCE public.%I FROM anon', seq);
        END IF;
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
            EXECUTE format('REVOKE ALL ON SEQUENCE public.%I FROM authenticated', seq);
        END IF;
        EXECUTE format('REVOKE ALL ON SEQUENCE public.%I FROM PUBLIC', seq);
    END LOOP;
END $$;

-- Indices para FKs sem cobertura apontados pelo Supabase Performance Advisor
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_tables WHERE schemaname = 'public' AND tablename = 'item_avaliacao_filtro') THEN
        CREATE INDEX IF NOT EXISTS idx_item_avaliacao_id_oferta ON public.item_avaliacao_filtro (id_oferta);
    END IF;
    IF EXISTS (SELECT 1 FROM pg_tables WHERE schemaname = 'public' AND tablename = 'catalogo_produto') THEN
        CREATE INDEX IF NOT EXISTS idx_catalogo_produto_sku ON public.catalogo_produto (sku);
    END IF;
END $$;
