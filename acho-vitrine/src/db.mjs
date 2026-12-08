import pg from 'pg';

const {Pool} = pg;
const LOCAL_HOSTS = new Set(['localhost', '127.0.0.1', 'postgres', 'acho-postgres', 'db']);

const APPROVED_OFFERS_SQL = `
  SELECT
    id, id_loja, id_externo, fonte_conector, modo_origem,
    sku_canonico, ean_gtin, titulo, url_original, url_afiliado, url_imagem,
    categoria_canonica, moeda, preco_atual, preco_original, preco_pix,
    texto_parcelamento, percentual_desconto, custo_efetivo_brl,
    desconto_real_calculado, desconto_real_verificado,
    preco_medio_30d, preco_mediana_30d, menor_preco_90d,
    internacional, imposto_estimado, codigo_cupom, descricao_cupom, tipo_cupom, valor_cupom,
    frete_gratis, custo_frete_minimo, avaliacao_media, total_avaliacoes,
    total_vendidos, vendedor_nome, loja_oficial, estoque_disponivel,
    em_estoque, score_qualidade, status_filtro, status_publicacao,
    coletado_em, avaliado_em, expira_em, criado_em, atualizado_em
  FROM oferta_externa
  WHERE status_filtro = 'APPROVED'
    AND em_estoque = true
    AND expira_em > NOW()
    AND ($1::boolean = false OR modo_origem <> 'SANDBOX')
  ORDER BY atualizado_em DESC, score_qualidade DESC NULLS LAST, coletado_em DESC
  LIMIT $2
`;

const toNum = v => (v === null || v === undefined ? undefined : Number(v));
const toInt = v => (v === null || v === undefined ? undefined : Math.round(Number(v)));
const toIso = v => {
  if (!v) return undefined;
  const d = v instanceof Date ? v : new Date(v);
  return Number.isFinite(d.getTime()) ? d.toISOString() : undefined;
};

/** Interpreta DB_URL/FILTER_DB_URL (inclusive jdbc:postgresql://) para conexão read-only rápida no Supabase 24h. */
export function parsePgConfig(env = process.env) {
  if (env.API_URL?.trim() && env.DIRECT_DB_FORCE !== 'true') {
    return null;
  }
  const rawUrl = (env.FILTER_DB_URL || env.DB_URL || env.DATABASE_URL || env.POSTGRES_URL || '').trim();
  if (!rawUrl) {
    return null;
  }

  let normalized = rawUrl;
  if (normalized.startsWith('jdbc:')) {
    normalized = normalized.slice(5);
  }
  let parsed;
  try {
    parsed = new URL(normalized);
  } catch {
    return null;
  }
  if (!['postgres:', 'postgresql:'].includes(parsed.protocol) || !parsed.hostname) {
    return null;
  }

  const host = parsed.hostname;
  const port = parsed.port ? Number(parsed.port) : 5432;
  const database = parsed.pathname.replace(/^\/+/, '') || 'postgres';
  const user =
    env.FILTER_DB_USERNAME?.trim() ||
    env.DB_USERNAME?.trim() ||
    env.PGUSER?.trim() ||
    (parsed.username ? decodeURIComponent(parsed.username) : '');
  const password =
    env.FILTER_DB_PASSWORD?.trim() ||
    env.DB_PASSWORD?.trim() ||
    env.PGPASSWORD?.trim() ||
    (parsed.password ? decodeURIComponent(parsed.password) : '');

  if (!user || !password) {
    return null;
  }

  const sslMode = parsed.searchParams.get('sslmode');
  const isRemote = !LOCAL_HOSTS.has(host.toLowerCase());
  const useSsl = sslMode ? sslMode !== 'disable' : isRemote;

  return {
    host,
    port,
    database,
    user,
    password,
    ssl: useSsl ? {rejectUnauthorized: false} : false,
    max: Math.max(1, Number(env.DIRECT_DB_POOL_MAX ?? 2)),
    idleTimeoutMillis: 15000,
    connectionTimeoutMillis: Math.max(1000, Number(env.DIRECT_DB_CONNECT_TIMEOUT_MS ?? 6000)),
    query_timeout: Math.max(1000, Number(env.DIRECT_DB_QUERY_TIMEOUT_MS ?? 6000)),
  };
}

/** Converte linha de oferta_externa para o contrato camelCase de OfertaFiltradaResponse. */
export function mapOfferRow(row) {
  return {
    id: row.id ? String(row.id) : undefined,
    retailer: row.id_loja,
    externalId: row.id_externo,
    connectorSource: row.fonte_conector,
    dataSourceMode: row.modo_origem,
    skuCanonical: row.sku_canonico ?? undefined,
    eanGtin: row.ean_gtin ?? undefined,
    title: row.titulo,
    urlOriginal: row.url_original,
    urlAffiliate: row.url_afiliado,
    imageUrl: row.url_imagem ?? undefined,
    canonicalCategory: row.categoria_canonica ?? undefined,
    currency: row.moeda || 'BRL',
    currentPrice: toNum(row.preco_atual),
    originalPrice: toNum(row.preco_original),
    pixOrCashPrice: toNum(row.preco_pix),
    installmentText: row.texto_parcelamento ?? undefined,
    discountPercentage: toNum(row.percentual_desconto),
    effectiveCostBrl: toNum(row.custo_efetivo_brl),
    realDiscountPercentage: toNum(row.desconto_real_calculado),
    realDiscountVerified: Boolean(row.desconto_real_verificado),
    historicalAvgPrice30d: toNum(row.preco_medio_30d),
    historicalMedianPrice30d: toNum(row.preco_mediana_30d),
    historicalLowestPrice90d: toNum(row.menor_preco_90d),
    isInternational: Boolean(row.internacional),
    estimatedImportTax: toNum(row.imposto_estimado),
    couponCode: row.codigo_cupom ?? undefined,
    couponDescription: row.descricao_cupom ?? undefined,
    couponType: row.tipo_cupom ?? undefined,
    couponDiscountValue: toNum(row.valor_cupom),
    freeShipping: Boolean(row.frete_gratis),
    minShippingCost: toNum(row.custo_frete_minimo),
    averageStars: toNum(row.avaliacao_media),
    reviewsCount: toInt(row.total_avaliacoes),
    soldCount: toInt(row.total_vendidos),
    sellerName: row.vendedor_nome ?? undefined,
    isOfficialStore: Boolean(row.loja_oficial),
    availableQuantity: toInt(row.estoque_disponivel),
    inStock: Boolean(row.em_estoque),
    qualityScore: toNum(row.score_qualidade),
    filterStatus: row.status_filtro,
    publicationStatus: row.status_publicacao,
    collectedAt: toIso(row.coletado_em),
    evaluatedAt: toIso(row.avaliado_em),
    expiresAt: toIso(row.expira_em),
    createdAt: toIso(row.criado_em),
    updatedAt: toIso(row.atualizado_em),
  };
}

export function createDirectOffersReader(env = process.env) {
  const cfg = parsePgConfig(env);
  if (!cfg) {
    return {enabled: false, async fetchApprovedOffers() { return null; }};
  }
  const blockSandbox = String(env.FILTER_BLOCK_SANDBOX_OFFERS ?? 'true').toLowerCase() !== 'false';
  let pool = null;

  return {
    enabled: true,
    async fetchApprovedOffers(limit = 150) {
      pool ??= new Pool(cfg);
      const {rows} = await pool.query(APPROVED_OFFERS_SQL, [blockSandbox, limit]);
      return rows.map(mapOfferRow);
    },
    async close() {
      if (pool) {
        await pool.end();
        pool = null;
      }
    },
  };
}
