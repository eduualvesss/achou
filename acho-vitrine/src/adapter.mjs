// Adaptador das APIs do pipeline de promoções para o contrato da vitrine.
//
// Formatos aceitos (detectados automaticamente, registro a registro):
//  • API de Filtros (Serviço 2): GET /api/v1/filter/offers → Page<OfertaFiltradaResponse>
//    (campos planos: currentPrice, retailer, qualityScore, filterStatus, realDiscountVerified…)
//  • Simulador local da API de Filtros: {totalApproved, offers: UnifiedOffer[]}
//  • API de Busca (Serviço 1): GET /ofertas/busca → AggregatedSearchResponse {offers: UnifiedOffer[]}
//    (campos aninhados: pricing.currentPrice, category.canonicalCategory, timestamps.collectedAt…)
//  • Contrato nativo da vitrine e nomes em português (precoAtual, titulo, loja…).
//
// Cada registro é validado individualmente: inválidos são descartados e contados
// (`rejected`) e ofertas reprovadas/expiradas pelo filtro antifraude nunca são
// exibidas (`blocked`), em vez de derrubar a vitrine inteira.
import {validOffer, risks, filterOffers, safeLink} from '../public/domain.js';
import {isBlockedSsrfHost} from './shopee.mjs';

const SHOPEE_IMG_HASH_RE = /^(?:[a-z]{2}-\d+-[a-z0-9_-]+|[0-9a-f]{32})(?:_tn)?$/i;
const SHOPEE_IMG_CDN_PREFIX = 'https://down-br.img.susercontent.com/file/';
const stripThumbSuffix = s => (s.endsWith('_tn') ? s.slice(0, -3) : s);

export function normalizeShopeeImageUrl(rawUrl) {
  if (typeof rawUrl !== 'string' || !rawUrl.trim()) return null;
  const trimmed = rawUrl.trim();
  let candidate = null;
  if (SHOPEE_IMG_HASH_RE.test(trimmed)) {
    candidate = SHOPEE_IMG_CDN_PREFIX + stripThumbSuffix(trimmed);
  } else if (trimmed.startsWith('/file/') || trimmed.startsWith('file/')) {
    const rest = trimmed.startsWith('/') ? trimmed.slice(6) : trimmed.slice(5);
    if (rest && !rest.includes('..') && !rest.includes('://')) {
      candidate = SHOPEE_IMG_CDN_PREFIX + stripThumbSuffix(rest);
    }
  } else {
    if (trimmed.startsWith('//')) candidate = 'https:' + trimmed;
    else if (/^http:\/\//i.test(trimmed)) candidate = 'https://' + trimmed.slice(7);
    else candidate = trimmed;
    try {
      const u = new URL(candidate);
      const host = u.hostname.toLowerCase();
      if ((host === 'cf.shopee.com.br' || host === 'cf.shopee.sg') && u.pathname.startsWith('/file/') && u.pathname.length > 6) {
        candidate = SHOPEE_IMG_CDN_PREFIX + stripThumbSuffix(u.pathname.slice(6));
      }
    } catch {
      return null;
    }
  }
  const safe = safeLink(candidate);
  if (!safe) return null;
  try {
    const u = new URL(safe);
    const host = u.hostname.toLowerCase();
    if (isBlockedSsrfHost(host)) return null;
    return safe;
  } catch {
    return null;
  }
}

const has = v => v !== undefined && v !== null && v !== '';
const get = (o, path) => path.split('.').reduce((v, k) => (v == null ? undefined : v[k]), o);
const pick = (o, paths) => { for (const p of paths) { const v = get(o, p); if (has(v)) return v; } };
const plain = s => String(s).normalize('NFD').replace(/\p{Diacritic}/gu, '').trim();
const slug = s => plain(s).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');

function text(v) {
  if (v && typeof v === 'object' && !Array.isArray(v)) v = pick(v, ['nome', 'name', 'titulo', 'title', 'descricao', 'canonicalCategory']);
  return has(v) && typeof v !== 'object' ? String(v).trim() || undefined : undefined;
}
function num(v) { const n = parseMoney(v); return Number.isFinite(n) && n >= 0 ? n : undefined; }
function int(v) { const n = num(v); return n === undefined ? undefined : Math.round(n); }
function bool(v) { if (typeof v === 'boolean') return v; if (v === 'true') return true; if (v === 'false') return false; }

export function parseMoney(v) {
  if (typeof v === 'number') return v;
  if (typeof v !== 'string') return NaN;
  let s = v.replace(/[^\d,.-]/g, '');
  if (s.includes(',')) s = s.replace(/\./g, '').replace(',', '.');        // 1.299,90
  else if (/^\d{1,3}(\.\d{3})+$/.test(s)) s = s.replace(/\./g, '');      // 1.299
  return s ? Number(s) : NaN;
}

// Identificadores de RetailerId do back-end → nome curto exibido na vitrine.
const retailers = {SHOPEE: 'Shopee', ALIEXPRESS: 'AliExpress', MERCADO_LIVRE: 'Mercado Livre', MERCADOLIVRE: 'Mercado Livre', AMAZON: 'Amazon', MAGALU: 'Magalu', MAGAZINE_LUIZA: 'Magalu', KABUM: 'KaBuM!', CASAS_BAHIA: 'Casas Bahia', AMERICANAS: 'Americanas', NETSHOES: 'Netshoes', SAMSUNG: 'Samsung', MOTOROLA: 'Motorola', ACER: 'Acer', ELECTROLUX: 'Electrolux', POLISHOP: 'Polishop', OSTER: 'Oster', PHILCO: 'Philco'};
export function storeName(v) {
  const t = text(v);
  if (!t) return undefined;
  return retailers[plain(t).toUpperCase().replace(/[\s-]+/g, '_')] || t;
}

// Taxonomia oficial de 13 categorias (slug kebab-case -> rótulo em PT-BR).
export const CATEGORY_TAXONOMY = {
  tecnologia: 'Tecnologia',
  informatica: 'Informática',
  computadores: 'Computadores',
  'celulares-e-smartphones': 'Celulares e smartphones',
  games: 'Games',
  eletrodomesticos: 'Eletrodomésticos',
  'casa-e-decoracao': 'Casa e decoração',
  'audio-e-video': 'Áudio e vídeo',
  moda: 'Moda',
  beleza: 'Beleza',
  'esporte-e-lazer': 'Esporte e lazer',
  ferramentas: 'Ferramentas',
  outros: 'Outros',
};

const categoryAliases = {
  TECNOLOGIA: 'tecnologia',
  ELETRONICOS: 'tecnologia',
  CAMERAS: 'tecnologia',
  INFORMATICA: 'informatica',
  HARDWARE: 'informatica',
  PERIFERICOS: 'informatica',
  ACESSORIOS: 'informatica',
  COMPUTADORES: 'computadores',
  NOTEBOOKS: 'computadores',
  CELULARES: 'celulares-e-smartphones',
  SMARTPHONES: 'celulares-e-smartphones',
  CELULARES_E_SMARTPHONES: 'celulares-e-smartphones',
  GAMES: 'games',
  ELETRODOMESTICOS: 'eletrodomesticos',
  ELETROPORTATEIS: 'eletrodomesticos',
  CASA: 'casa-e-decoracao',
  CASA_E_DECORACAO: 'casa-e-decoracao',
  MOVEIS: 'casa-e-decoracao',
  AUDIO: 'audio-e-video',
  TV_E_VIDEO: 'audio-e-video',
  AUDIO_E_VIDEO: 'audio-e-video',
  MODA: 'moda',
  CALCADOS: 'moda',
  BELEZA: 'beleza',
  BELEZA_E_PERFUMARIA: 'beleza',
  SAUDE: 'beleza',
  ESPORTES: 'esporte-e-lazer',
  ESPORTE_E_LAZER: 'esporte-e-lazer',
  FERRAMENTAS: 'ferramentas',
  OUTROS: 'outros',
};

const genericConnectorCategories = new Set(['GERAL', 'MLB_CATALOGO', 'AMAZON_BR', 'VAREJO_NACIONAL', 'IMPORTADOS']);
const titleCategoryHints = [
  [/\b(smartphone|celular|iphone|galaxy\s?[sazm]\d*|motorola|moto\s?g|edge|razr|redmi|xiaomi)\b/, 'celulares-e-smartphones'],
  [/\b(console|playstation|ps5|ps4|xbox|nintendo|switch|rog\s?ally|retroid|controle|gamepad)\b/, 'games'],
  [/\b(notebook|macbook|chromebook|ultrabook|desktop|pc\s?gamer|predator|aspire)\b/, 'computadores'],
  [/\b(fone|jbl|caixa de som|headset|earbuds|airpods|soundbar|microfone|smart\s?tv|oled|qled|televisor|fire\s?tv|tv\s+\d+)\b/, 'audio-e-video'],
  [/\b(monitor|ssd|nvme|teclado|mouse|placa de video|rtx|rx\s?\d+|ryzen|processador|memoria ram|roteador|fonte\s)\b/, 'informatica'],
  [/\b(air\s?fryer|cafeteira|aspirador|fritadeira|liquidificador|batedeira|geladeira|lavadora|fogao|micro-?ondas|ar-?condicionado)\b/, 'eletrodomesticos'],
  [/\b(kindle|echo\s?(dot|pop|show)|alexa|smartwatch|tablet|galaxy tab|ipad|drone|projetor)\b/, 'tecnologia'],
  [/\b(furadeira|parafusadeira|serra|esmerilhadeira|multimetro|ferramenta)\b/, 'ferramentas'],
  [/\b(bicicleta|esteira|camping|garrafa termica|stanley|esporte|fitness)\b/, 'esporte-e-lazer'],
  [/\b(skincare|perfume|secador|chapinha|barbeador|beleza|protetor solar)\b/, 'beleza'],
  [/\b(tenis|sapato|camiseta|jaqueta|mochila|calcado)\b/, 'moda'],
  [/\b(colchao|travesseiro|sofa|mesa|cadeira|luminaria|decoracao|casa)\b/, 'casa-e-decoracao'],
];

function inferCategorySlugFromTitle(title) {
  if (!title) return 'outros';
  const norm = plain(title).toLowerCase();
  for (const [re, catSlug] of titleCategoryHints) {
    if (re.test(norm)) return catSlug;
  }
  return 'outros';
}

export function resolveCategory(v, title) {
  const t = text(v);
  let catSlug;
  if (!t) {
    catSlug = inferCategorySlugFromTitle(title);
  } else {
    const key = plain(t).toUpperCase().replace(/[\s-]+/g, '_');
    const dashed = plain(t).toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');
    if (genericConnectorCategories.has(key)) {
      catSlug = inferCategorySlugFromTitle(title);
    } else if (CATEGORY_TAXONOMY[dashed]) {
      catSlug = dashed;
    } else if (categoryAliases[key]) {
      catSlug = categoryAliases[key];
    } else {
      catSlug = inferCategorySlugFromTitle(t) !== 'outros' ? inferCategorySlugFromTitle(t) : inferCategorySlugFromTitle(title);
    }
  }
  return {slug: catSlug, label: CATEGORY_TAXONOMY[catSlug] || 'Outros'};
}

const riskAliases = {LOW: 'BAIXO', BAIXA: 'BAIXO', MEDIUM: 'MODERADO', MEDIO: 'MODERADO', MODERADA: 'MODERADO', HIGH: 'ALTO', ALTA: 'ALTO', UNKNOWN: 'INDETERMINADO', DESCONHECIDO: 'INDETERMINADO'};
export function normalizeRisk(v) {
  if (!has(v)) return 'INDETERMINADO';
  const key = plain(v).toUpperCase().replace(/^RISCO[_\s-]*/, '');
  const risk = riskAliases[key] || key;
  return risks.includes(risk) ? risk : 'INDETERMINADO';
}

function isoDate(v) {
  if (!has(v)) return undefined;
  let t;
  if (Array.isArray(v)) { const [y, mo = 1, d = 1, h = 0, mi = 0, s = 0] = v; t = new Date(y, mo - 1, d, h, mi, s).getTime(); }
  else if (typeof v === 'number') t = v < 1e12 ? v * 1000 : v;
  else t = Date.parse(v);
  return Number.isFinite(t) ? new Date(t).toISOString() : undefined;
}

export function computeFreshnessBadge({createdAt, updatedAt, nowMs = Date.now(), freshnessHours = 24}) {
  const windowMs = Math.max(1, Number(freshnessHours) || 24) * 3600000;
  const createdMs = createdAt ? Date.parse(createdAt) : NaN;
  const updatedMs = updatedAt ? Date.parse(updatedAt) : NaN;
  if (Number.isFinite(createdMs) && nowMs - createdMs >= -60000 && nowMs - createdMs <= windowMs) {
    return 'NOVO';
  }
  if (Number.isFinite(updatedMs) && nowMs - updatedMs >= -60000 && nowMs - updatedMs <= windowMs) {
    return Number.isFinite(createdMs) ? 'ATUALIZADO' : 'NOVO';
  }
  return null;
}

const fmt = n => n.toLocaleString('pt-BR', {maximumFractionDigits: 1});

/**
 * Risco a partir dos critérios auditáveis do próprio back-end:
 *  - APPROVED + desconto real verificado pelo histórico                          → BAIXO
 *  - APPROVED + loja oficial verificada pelo varejo e aprovada pelo Achô (REAL)   → BAIXO
 *  - APPROVED sem histórico, vendedor não oficial e sinais fracos de confiança
 *    (nota de qualidade < 60, < 50 avaliações ou nota < 4,3)                     → ALTO
 *  - APPROVED sem histórico suficiente para verificar (demais casos / sandbox)    → MODERADO
 *  - sem veredito do filtro na resposta                                          → INDETERMINADO
 * REJECTED/EXPIRED não chegam aqui (são bloqueadas antes).
 */
function deriveRisk(status, x) {
  const facts = [];
  if (x.seller) facts.push(`Vendedor: ${x.seller}${x.officialStore ? ' (loja oficial)' : ''}.`);
  else if (x.officialStore) facts.push('Loja oficial.');
  if (x.rating) facts.push(`Nota ${fmt(x.rating)} de 5${x.reviews ? ` em ${x.reviews.toLocaleString('pt-BR')} avaliações` : ''}.`);
  const score = x.qualityScore !== undefined ? ` (nota de qualidade ${Math.round(x.qualityScore)}/100)` : '';
  if (status === 'APPROVED' && x.siteStripe && !x.sandbox)
    return {risk: 'BAIXO', reason: [`Seleção oficial Amazon Brasil com link SiteStripe aprovada no filtro do Achô${score}. Confirme preço e disponibilidade atualizados diretamente na Amazon.`, ...facts].join(' ')};
  if (status === 'APPROVED' && x.discountVerified)
    return {risk: 'BAIXO', reason: [`Aprovada pelo filtro antifraude${score}. Desconto real${x.realDiscount ? ` de ${fmt(x.realDiscount)}%` : ''} confirmado pelo histórico de preços.`, ...facts].join(' ')};
  if (status === 'APPROVED' && x.officialStore && !x.sandbox)
    return {risk: 'BAIXO', reason: [`Loja oficial verificada pelo varejo e aprovada pelo filtro antifraude do Achô${score}.`, ...facts].join(' ')};
  if (status === 'APPROVED') {
    const lowScore = x.qualityScore !== undefined && x.qualityScore < 60;
    const lowReviews = x.reviews !== undefined && x.reviews < 50;
    const borderlineRating = x.rating !== undefined && x.rating < 4.3;
    if (!x.officialStore && (lowScore || lowReviews || borderlineRating)) {
      const alerts = [];
      if (lowScore) alerts.push('pontuação de qualidade baixa');
      if (lowReviews) alerts.push('poucas avaliações');
      if (borderlineRating) alerts.push('avaliação no limite mínimo');
      return {
        risk: 'ALTO',
        reason: [`Aprovada no limite pelo filtro antifraude${score}, sem histórico de preços e de vendedor não oficial (${alerts.join(', ')}).`, ...facts].join(' '),
      };
    }
    return {risk: 'MODERADO', reason: [`Aprovada pelo filtro antifraude${score}, mas ainda sem histórico suficiente para confirmar o desconto anunciado.`, ...facts].join(' ')};
  }
  return {risk: 'INDETERMINADO', reason: ['Oferta coletada na loja, ainda sem avaliação do filtro antifraude.', ...facts].join(' ')};
}

/** Converte um registro de qualquer formato aceito. Retorna null, ou {blocked:true} para reprovadas/expiradas. */
export function adaptOffer(raw, fetchedAt = new Date().toISOString(), options = {}) {
  if (!raw || typeof raw !== 'object') return null;
  const status = text(pick(raw, ['filterStatus', 'status', 'statusFiltro']))?.toUpperCase();
  if (status === 'REJECTED' || status === 'EXPIRED') return {blocked: true};

  const sandbox = plain(pick(raw, ['dataSourceMode', 'modoOrigem']) ?? '').toUpperCase() === 'SANDBOX' || raw.sandbox === true;
  const connectorSource = text(pick(raw, ['connectorSource', 'fonteConector']))?.toUpperCase();
  const isSiteStripe = connectorSource === 'AMAZON_SITESTRIPE';
  const isShopeeCurated = connectorSource === 'SHOPEE_CURATED'
    || connectorSource === 'SHOPEE_CURATED_12_12'
    || connectorSource === 'SHOPEE_12_12';
  const price = parseMoney(pick(raw, ['price', 'pricing.currentPrice', 'currentPrice', 'precoAtual', 'preco_atual', 'precoPromocional', 'preco', 'valor', 'salePrice']));
  const originalRaw = pick(raw, ['originalPrice', 'pricing.originalPrice', 'precoOriginal', 'preco_original', 'precoAntigo', 'precoDe', 'valorOriginal', 'oldPrice', 'listPrice']);
  let title = text(pick(raw, ['title', 'titulo', 'nome', 'name', 'produto', 'product']));
  if (title && sandbox) title = title.replace(/^\[SANDBOX\]\s*/i, '');
  const store = storeName(pick(raw, ['store', 'loja', 'retailer', 'idLoja', 'marketplace', 'site']));
  const externalId = text(pick(raw, ['externalId', 'idExterno']));
  const rawId = pick(raw, ['id', 'internalId', 'codigo', '_id', 'uuid']);
  const couponCode = text(pick(raw, ['couponCode', 'coupon.code', 'codigoCupom', 'cupom']));
  const international = bool(pick(raw, ['international', 'isInternational', 'pricing.isInternational', 'internacional']));
  const inStockVal = bool(pick(raw, ['inStock', 'emEstoque', 'stock.inStock']));

  // Dados extras opcionais: alimentam a mensagem atrativa e os detalhes.
  const x = {
    sandbox: sandbox || undefined,
    seller: text(pick(raw, ['seller.name', 'sellerName', 'vendedorNome', 'vendedor', 'seller'])),
    officialStore: bool(pick(raw, ['seller.isOfficialStore', 'isOfficialStore', 'officialStore', 'lojaOficial'])),
    rating: num(pick(raw, ['rating.averageStars', 'averageStars', 'avaliacaoMedia', 'rating'])),
    reviews: int(pick(raw, ['rating.reviewsCount', 'reviewsCount', 'totalAvaliacoes', 'reviews'])),
    sold: int(pick(raw, ['rating.soldCount', 'soldCount', 'totalVendidos', 'sold'])),
    freeShipping: bool(pick(raw, ['shipping.freeShipping', 'freeShipping', 'freteGratis'])),
    shippingCost: num(pick(raw, ['shipping.minShippingCost', 'minShippingCost', 'custoFreteMinimo', 'shippingCost'])),
    stock: int(pick(raw, ['stock.availableQuantity', 'availableQuantity', 'estoqueDisponivel', 'stock'])),
    pixPrice: num(pick(raw, ['pricing.pixOrCashPrice', 'pixOrCashPrice', 'precoPix', 'pixPrice'])),
    installment: text(pick(raw, ['pricing.installmentText', 'installmentText', 'parcelamento', 'installment'])),
    international,
    importTax: num(pick(raw, ['pricing.estimatedImportTax', 'estimatedImportTax', 'impostoEstimado', 'importTax'])),
    effectiveCost: num(pick(raw, ['effectiveCostBrl', 'custoEfetivoBrl', 'effectiveCost'])),
    couponCode,
    couponDescription: text(pick(raw, ['couponDescription', 'coupon.discountDescription', 'coupon.description', 'descricaoCupom'])),
    couponType: text(pick(raw, ['couponType', 'coupon.discountType', 'tipoCupom'])),
    couponValue: num(pick(raw, ['coupon.discountValue', 'couponDiscountValue', 'valorCupom', 'couponValue'])),
    lowestPrice90d: num(pick(raw, ['historicalLowestPrice90d', 'menorPreco90d', 'lowestPrice90d'])),
    medianPrice30d: num(pick(raw, ['historicalMedianPrice30d', 'precoMediana30d', 'medianPrice30d'])),
    realDiscount: num(pick(raw, ['realDiscountPercentage', 'descontoRealCalculado', 'realDiscount'])),
    discountVerified: bool(pick(raw, ['realDiscountVerified', 'descontoRealVerificado', 'discountVerified'])),
    qualityScore: num(pick(raw, ['qualityScore', 'scoreQualidade'])),
    siteStripe: isSiteStripe || undefined,
  };
  for (const k of Object.keys(x)) if (x[k] === undefined) delete x[k];

  const explicitRisk = pick(raw, ['risk', 'risco', 'nivelRisco', 'nivel_risco', 'riskLevel']);
  const derived = deriveRisk(status, x);
  const heat = Number(pick(raw, ['heat', 'qualityScore', 'scoreQualidade', 'calor', 'temperatura', 'score', 'pontuacao']));
  delete x.qualityScore;
  delete x.siteStripe;

  const explicitOriginal = has(originalRaw) ? parseMoney(originalRaw) : NaN;
  const fallbackOriginal = x.medianPrice30d > price ? x.medianPrice30d : price;
  const originalPrice = Number.isFinite(explicitOriginal) && explicitOriginal > 0 ? explicitOriginal : fallbackOriginal;

  const cat = resolveCategory(pick(raw, ['category.canonicalCategory', 'canonicalCategory', 'categoriaCanonica', 'categorySlug', 'category', 'categoria']), title);
  const createdAt = isoDate(pick(raw, ['createdAt', 'criadoEm', 'criado_em', 'insertedAt']));
  const updatedAt = isoDate(pick(raw, ['updatedAt', 'atualizadoEm', 'evaluatedAt', 'avaliadoEm', 'timestamps.collectedAt', 'collectedAt', 'coletadoEm', 'dataAtualizacao', 'updated_at', 'dataColeta', 'createdAt'])) || fetchedAt;
  const nowMs = Number.isFinite(options.nowMs) ? options.nowMs : (Date.parse(fetchedAt) || Date.now());
  const freshnessHours = options.freshnessHours ?? 24;
  const explicitBadge = raw.freshnessBadge === 'NOVO' || raw.freshnessBadge === 'ATUALIZADO' || raw.freshnessBadge === null
    ? raw.freshnessBadge
    : undefined;
  const freshnessBadge = explicitBadge !== undefined
    ? explicitBadge
    : computeFreshnessBadge({createdAt, updatedAt, nowMs, freshnessHours});

  const explicitCampaignBadge = text(pick(raw, ['campaignBadge', 'campaignTag', 'seloCampanha']));
  const has1212Tag = (connectorSource && (connectorSource.includes('12_12') || connectorSource.includes('1212')))
    || explicitCampaignBadge === '12.12'
    || (store === 'Shopee' && (/\b12[.\-/]12\b/i.test(`${title || ''} ${couponCode || ''}`) || options.shopeeCampaign1212 === true));
  const campaignBadge = has1212Tag ? '12.12' : undefined;
  const rawImageUrl = text(pick(raw, ['imageUrl', 'urlImagem', 'imagem', 'imagemUrl', 'image', 'thumbnail', 'foto'])) ?? null;
  const imageUrl = (store === 'Shopee' && rawImageUrl) ? (normalizeShopeeImageUrl(rawImageUrl) ?? rawImageUrl) : rawImageUrl;

  return {
    id: has(rawId) ? String(rawId) : store && (externalId || title) ? slug(store + '-' + (externalId || title)) : undefined,
    title,
    store,
    category: cat.label,
    categorySlug: cat.slug,
    type: text(pick(raw, ['type', 'tipo', 'tipoOferta', 'tipo_oferta', 'offerType'])) || ((couponCode || x.couponValue > 0) ? 'Cupom' : isSiteStripe ? 'SiteStripe Amazon' : isShopeeCurated ? 'Curadoria Shopee' : international ? 'Internacional' : 'Desconto direto'),
    originalPrice,
    price,
    risk: has(explicitRisk) ? normalizeRisk(explicitRisk) : derived.risk,
    riskReason: text(pick(raw, ['riskReason', 'justificativaRisco', 'justificativa', 'motivoRisco', 'motivo'])) || derived.reason,
    heat: Number.isFinite(heat) ? Math.max(0, Math.min(100, heat)) : 0,
    ...(createdAt ? {createdAt} : {}),
    updatedAt,
    expiresAt: isoDate(pick(raw, ['expiresAt', 'timestamps.expiresAt', 'expiraEm', 'validade', 'dataExpiracao', 'expires_at'])) ?? null,
    freshnessBadge,
    ...(campaignBadge ? {campaignBadge} : {}),
    inStock: inStockVal !== undefined ? inStockVal : true,
    url: text(pick(raw, ['url', 'urlAffiliate', 'urlAfiliado', 'urlOriginal', 'link', 'linkLoja', 'urlProduto', 'productUrl'])) ?? null,
    imageUrl,
    ...x,
  };
}

const envelopes = ['offers', 'content', 'promocoes', 'ofertas', 'data', 'items', 'results'];
export function extractList(data, depth = 0) {
  if (Array.isArray(data)) return data;
  if (!data || typeof data !== 'object' || depth > 1) return null;
  for (const k of envelopes) { const found = extractList(data[k], depth + 1); if (found) return found; }
  return null;
}

/** Retorna {offers, rejected, blocked} ou null quando a resposta não contém lista alguma. */
export function normalizeOffers(data, fetchedAt = new Date().toISOString(), options = {}) {
  const list = extractList(data);
  if (!list) return null;
  const seen = new Set(), offers = [];
  let rejected = 0, blocked = 0;
  for (const raw of list) {
    const o = adaptOffer(raw, fetchedAt, options);
    if (o?.blocked) blocked++;
    else if (o && validOffer(o) && !seen.has(o.id)) { seen.add(o.id); offers.push(o); }
    else rejected++;
  }
  return {offers, rejected, blocked};
}

function splitParamTokens(raw) {
  if (!raw) return [];
  const arr = Array.isArray(raw) ? raw : [raw];
  const out = [];
  for (const item of arr) {
    for (const part of String(item).split(',')) {
      const trimmed = part.trim();
      if (trimmed) out.push(trimmed);
    }
  }
  return out;
}

function parseBoolParam(raw, fallback = false) {
  if (raw === undefined || raw === null || raw === '') return fallback;
  const s = String(raw).trim().toLowerCase();
  if (s === 'true' || s === '1') return true;
  if (s === 'false' || s === '0') return false;
  return fallback;
}

/** Aplica ordenação e filtros server-side equivalentes ao GET /api/offers (RF1, RF4, RF5, RF6). */
export function applyOfferQuery(offers, query = {}, now = Date.now()) {
  const stores = splitParamTokens(query.retailer ?? query.store).map(t => storeName(t) || t);
  const categories = splitParamTokens(query.category).map(t => resolveCategory(t).slug);
  const f = {
    q: query.search ?? query.q ?? '',
    stores,
    categories,
    minPrice: query.minPrice,
    maxPrice: query.maxPrice,
    minScore: query.minScore,
    onlyInStock: parseBoolParam(query.onlyInStock, false),
    onlyNotExpired: parseBoolParam(query.onlyNotExpired, true),
    onlyFreeShipping: parseBoolParam(query.onlyFreeShipping, false),
    onlyWithCoupon: parseBoolParam(query.onlyWithCoupon, false),
    campaign: query.campaign,
    sort: query.sort || 'recent',
  };
  return filterOffers(offers, f, now);
}

export function computeCategoryCounts(offers) {
  const counts = {};
  for (const slugKey of Object.keys(CATEGORY_TAXONOMY)) {
    counts[slugKey] = 0;
  }
  for (const o of offers) {
    const key = o.categorySlug || resolveCategory(o.category, o.title).slug;
    counts[key] = (counts[key] || 0) + 1;
  }
  return counts;
}
