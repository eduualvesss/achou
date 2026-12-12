import http from 'node:http';
import {timingSafeEqual} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {gzipSync} from 'node:zlib';
import {demoSnapshot} from './src/demo.mjs';
import {normalizeOffers, applyOfferQuery, computeCategoryCounts} from './src/adapter.mjs';
import {resolveUpstreamConfig} from './src/upstream.mjs';
import {createDirectOffersReader} from './src/db.mjs';
import {
  resolveServerAmazonTag,
  buildAmazonSiteStripeUrl,
  amazonSiteStripeShortcuts,
} from './src/amazon.mjs';
import {
  ALLOWED_SHOPEE_AFFILIATE_HOSTS,
  isBlockedSsrfHost,
  resolveServerShopeeAffiliateId,
  resolveServerShopeeSubId,
  buildShopeeSiteStripeUrl,
  shopeeSiteStripeShortcuts,
  resolveShopeeSiteStripeLink,
  validateShopeeLink,
} from './src/shopee.mjs';
import {
  buildAmazonSupportShareData,
  classifyAmazonInput,
  extractAmazonAsin,
  isAmazonMobileShortLink,
  normalizeStoreSearchTerm,
  safeLink,
} from './public/domain.js';

const {
  upstreamUrl: base,
  searchCollectUrl,
  apiKey,
  searchApiKey,
  timeoutMs,
  collectTimeoutMs,
  collectCooldownMs,
  autoCollectIntervalMs,
} = resolveUpstreamConfig(process.env); // X-Internal-Api-Key das APIs internas (fica só no servidor)

const shopeeImportToken = String(process.env.SHOPEE_IMPORT_TOKEN || '').trim();
const searchServiceBase = String(process.env.SEARCH_SERVICE_URL || '').trim() || searchCollectUrl || '';
const shopeeImportUpstreamUrl = searchServiceBase ? new URL('/ofertas/shopee/manual/lote', searchServiceBase).href : '';
const amazonImportUpstreamUrl = searchServiceBase ? new URL('/ofertas/amazon/sitestripe', searchServiceBase).href : '';

const directDb = createDirectOffersReader(process.env);
const cacheMs = Math.max(0, Number(process.env.CACHE_MS ?? 30000)); // evita polling excessivo mantendo dados frescos
const staleMaxMs = Math.max(cacheMs, Number(process.env.STALE_MAX_MS ?? 180000)); // 3 min stale-while-revalidate
const freshnessHours = Math.max(1, Number(process.env.VITRINE_FRESHNESS_HOURS ?? 24) || 24);
function isShopeeCampaign1212Active(env = process.env) {
  const raw = String(env.SHOPEE_CAMPAIGN_1212 ?? 'auto').trim().toLowerCase();
  if (raw === 'true' || raw === '1') return true;
  if (raw === 'false' || raw === '0') return false;
  const brNow = new Date(Date.now() - 3 * 3600_000);
  return brNow.getUTCMonth() === 11 && brNow.getUTCDate() >= 11 && brNow.getUTCDate() <= 13;
}
const shopeeCampaign1212 = isShopeeCampaign1212Active(process.env);

const routes = {'/': 'index.html', '/app.js': 'app.js', '/domain.js': 'domain.js', '/style.css': 'style.css'};
const types = {html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8', css: 'text/css; charset=utf-8', svg: 'image/svg+xml', webp: 'image/webp', png: 'image/png'};
const COMPRESSIBLE_MIME = /^(application\/json|text\/|image\/svg\+xml)/;
const csp = "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' https:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'";

const serverAmazonTag = resolveServerAmazonTag(process.env);
const serverShopeeAffiliateId = resolveServerShopeeAffiliateId(process.env);
const serverShopeeSubId = resolveServerShopeeSubId(process.env);
const publicAmazonConfig = {
  enabled: true,
  shareEnabled: true,
  shortcuts: amazonSiteStripeShortcuts(serverAmazonTag).map(({id, label, path}) => ({id, label, path})),
};
const publicShopeeConfig = {
  enabled: true,
  shareEnabled: true,
  mode: 'sitestripe',
  affiliateDomains: [...ALLOWED_SHOPEE_AFFILIATE_HOSTS],
  shortcuts: shopeeSiteStripeShortcuts(serverShopeeAffiliateId, serverShopeeSubId).map(({id, label, path}) => ({id, label, path})),
};

const RETRY_STATUSES = new Set([502, 503, 504]);
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function isRetryableColdStart(response) {
  if (RETRY_STATUSES.has(response.status)) return true;
  if (response.status === 500 && typeof response.clone === 'function') {
    try {
      const snippet = await response.clone().text();
      return snippet.includes('FUNCTION_INVOCATION_FAILED') || snippet.includes('$PORT=');
    } catch {
      return false;
    }
  }
  return false;
}

async function fetchWithRetry(url, makeOptions, retries = 2) {
  let lastError;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      const response = await fetch(url, makeOptions());
      if (!(await isRetryableColdStart(response)) || attempt === retries) {
        return response;
      }
      lastError = Error('upstream HTTP ' + response.status);
    } catch (error) {
      lastError = error;
      if (attempt === retries) throw error;
    }
    await sleep(1800);
  }
  throw lastError;
}

async function fetchDirectDatabase() {
  const fetchedAt = new Date().toISOString();
  const rows = await directDb.fetchApprovedOffers(2000);
  if (!Array.isArray(rows)) return null;
  const result = normalizeOffers(rows, fetchedAt, {freshnessHours, shopeeCampaign1212});
  if (!result) throw Error('contrato: resposta direta do banco inválida');
  return {status: 200, body: {mode: 'live', source: 'direct-db', fetchedAt, freshnessHours, amazon: publicAmazonConfig, shopee: publicShopeeConfig, ...result}};
}

function buildUpstreamUrlWithQuery(baseUrl, queryParams) {
  const target = new URL(baseUrl);
  if (!queryParams) return target.href;
  const forwardMap = [
    ['sort', 'sort'],
    ['minPrice', 'minPrice'],
    ['maxPrice', 'maxPrice'],
    ['minScore', 'minScore'],
    ['onlyInStock', 'onlyInStock'],
    ['onlyNotExpired', 'onlyNotExpired'],
    ['onlyFreeShipping', 'onlyFreeShipping'],
    ['onlyWithCoupon', 'onlyWithCoupon'],
    ['search', 'search'],
    ['q', 'search'],
  ];
  for (const [src, dst] of forwardMap) {
    const val = queryParams.get(src);
    if (val !== null && val !== '') target.searchParams.set(dst, val);
  }
  const retailers = queryParams.getAll('retailer').filter(Boolean);
  if (retailers.length) target.searchParams.set('retailer', retailers.join(','));
  const categories = queryParams.getAll('category').filter(Boolean);
  if (categories.length) target.searchParams.set('category', categories.join(','));
  if ((queryParams.get('search') || queryParams.get('q')) && !queryParams.get('size') && !target.searchParams.has('size')) {
    target.searchParams.set('size', '200');
  }
  return target.href;
}

async function fetchUpstream(queryParams = null) {
  const fetchedAt = new Date().toISOString();
  const headers = {Accept: 'application/json'};
  if (apiKey) headers['X-Internal-Api-Key'] = apiKey;
  const targetUrl = buildUpstreamUrlWithQuery(base, queryParams);
  const response = await fetchWithRetry(
    targetUrl,
    () => ({signal: AbortSignal.timeout(timeoutMs), headers}),
    2,
  );
  if (!response.ok) throw Error('upstream HTTP ' + response.status);
  const result = normalizeOffers(await response.json(), fetchedAt, {freshnessHours, shopeeCampaign1212});
  if (!result) throw Error('contrato: nenhuma lista de ofertas na resposta');
  if (result.rejected) console.warn(`Achô: ${result.rejected} registro(s) ignorado(s) por dados incompletos ou inválidos.`);
  if (!result.offers.length && result.rejected) throw Error('contrato: nenhum registro válido');
  return {status: 200, body: {mode: 'live', source: 'api-filtros', fetchedAt, freshnessHours, amazon: publicAmazonConfig, shopee: publicShopeeConfig, ...result}};
}

let cache = null;
let lastGoodResponse = null;
let inflight = null;

async function refreshOffers() {
  if (inflight) return inflight;
  inflight = (async () => {
    try {
      let value = null;
      if (directDb.enabled) {
        try {
          value = await fetchDirectDatabase();
        } catch (dbErr) {
          console.warn('Achô: falha na leitura direta do banco 24h, tentando api-filtros —', dbErr.message);
        }
      }
      if (!value && base) {
        value = await fetchUpstream();
      }
      if (value && value.status === 200) {
        cache = {at: Date.now(), value};
        lastGoodResponse = {at: Date.now(), value};
        return value;
      }
    } catch (error) {
      console.error('Achô: falha ao carregar ofertas ao vivo —', error.message);
    }
    if (lastGoodResponse && Date.now() - lastGoodResponse.at <= staleMaxMs) {
      return {status: 200, body: {...lastGoodResponse.value.body, stale: true}};
    }
    return {status: 502, body: {error: 'API indisponível ou contrato incompatível'}};
  })();
  try {
    return await inflight;
  } finally {
    inflight = null;
  }
}

function parseOfferQueryParams(searchParams) {
  if (!searchParams) return {hasFilters: false, query: {}};
  const getAllOrComma = key => searchParams.getAll(key).flatMap(v => String(v).split(',')).map(v => v.trim()).filter(Boolean);
  const query = {
    sort: searchParams.get('sort') || 'recent',
    minPrice: searchParams.get('minPrice') ?? undefined,
    maxPrice: searchParams.get('maxPrice') ?? undefined,
    minScore: searchParams.get('minScore') ?? undefined,
    onlyInStock: searchParams.get('onlyInStock') ?? undefined,
    onlyNotExpired: searchParams.get('onlyNotExpired') ?? undefined,
    onlyFreeShipping: searchParams.get('onlyFreeShipping') ?? undefined,
    onlyWithCoupon: searchParams.get('onlyWithCoupon') ?? undefined,
    campaign: searchParams.get('campaign') ?? undefined,
    retailer: getAllOrComma('retailer'),
    category: getAllOrComma('category'),
    search: searchParams.get('search') ?? searchParams.get('q') ?? '',
  };
  const hasFilters = Boolean(
    query.minPrice || query.maxPrice || query.minScore || query.onlyInStock || query.onlyNotExpired
    || query.onlyFreeShipping || query.onlyWithCoupon || query.campaign || query.retailer.length || query.category.length || query.search
  );
  return {hasFilters, query};
}

function finalizeOffersResponse(res, searchParams) {
  if (res.status !== 200 || !Array.isArray(res.body?.offers)) return res;
  const {query} = parseOfferQueryParams(searchParams);
  const categoryCounts = computeCategoryCounts(res.body.offers);
  const filteredOffers = applyOfferQuery(res.body.offers, query);
  return {
    status: 200,
    body: {
      ...res.body,
      freshnessHours,
      categoryCounts,
      totalFiltered: filteredOffers.length,
      offers: filteredOffers,
    },
  };
}

async function offers({forceFresh = false, searchParams = null} = {}) {
  if (!directDb.enabled && !base) {
    const demoOffers = demoSnapshot(Date.now(), freshnessHours);
    const demoRes = {
      status: 200,
      body: {
        mode: 'demo',
        fetchedAt: new Date().toISOString(),
        freshnessHours,
        rejected: 0,
        blocked: 0,
        amazon: publicAmazonConfig,
        shopee: publicShopeeConfig,
        offers: demoOffers,
      },
    };
    return finalizeOffersResponse(demoRes, searchParams);
  }
  const {hasFilters} = parseOfferQueryParams(searchParams);
  if (!directDb.enabled && base && hasFilters) {
    try {
      const upstreamFiltered = await fetchUpstream(searchParams);
      return finalizeOffersResponse(upstreamFiltered, searchParams);
    } catch (error) {
      console.warn('Achô: falha na consulta filtrada upstream, aplicando filtro no cache —', error.message);
    }
  }
  const age = cache ? Date.now() - cache.at : Infinity;
  let baseRes;
  if (!forceFresh && age < cacheMs) {
    baseRes = cache.value;
  } else if (!forceFresh && cache && age < staleMaxMs) {
    void refreshOffers(); // stale-while-revalidate: entrega cache imediato e revalida em segundo plano
    baseRes = cache.value;
  } else {
    baseRes = await refreshOffers();
  }
  return finalizeOffersResponse(baseRes, searchParams);
}

let collectInflight = null;
let lastCollectAt = 0;
let lastCollectionSummary = null;
const searchInflightByTerm = new Map();
const lastSearchByTerm = new Map();

function summarizeCollection(payload, durationMs) {
  const statuses = Array.isArray(payload?.storeStatuses) ? payload.storeStatuses : [];
  const stores = statuses.map(s => ({
    retailer: s.retailer || null,
    status: s.status || 'UNKNOWN',
    mode: s.mode || null,
    returned: Number(s.offersReturned ?? s.returnedCount ?? 0),
    latencyMs: Number(s.latencyMs ?? 0),
    error: s.message || s.errorMessage || null,
  }));
  return {
    collected: Number(payload?.totalReturned ?? payload?.offers?.length ?? 0),
    approved: payload?.filterDispatch?.approvedCount ?? null,
    rejected: payload?.filterDispatch?.rejectedCount ?? null,
    dispatchStatus: payload?.filterDispatch?.status ?? null,
    storesOk: stores.filter(s => s.status === 'SUCCESS').length,
    storesTotal: stores.length,
    stores,
    durationMs,
  };
}

async function runCollect({termo = '', force = false, pagina = 1, limite = null} = {}) {
  if (!searchCollectUrl) {
    const current = await offers();
    return {status: current.status, body: {...current.body, skipped: true}};
  }

  const rawTerm = String(termo || '').trim().slice(0, 80);
  const normalizedTerm = rawTerm ? normalizeStoreSearchTerm(rawTerm) : '';
  const safePage = Math.max(1, Math.min(10, Number.isFinite(Number(pagina)) ? Math.trunc(Number(pagina)) : 1));
  const rawLimit = (limite !== null && limite !== undefined && limite !== '') ? Number(limite) : (safePage > 1 ? 80 : null);
  const safeLimit = Number.isFinite(rawLimit) && rawLimit > 0 ? Math.max(10, Math.min(100, Math.trunc(rawLimit))) : null;

  if (normalizedTerm) {
    if (lastSearchByTerm.size > 200) lastSearchByTerm.clear();
    const termKey = `${normalizedTerm}#p${safePage}`;
    const termCooldown = Math.min(collectCooldownMs, 10000);
    const prevAt = lastSearchByTerm.get(termKey) || 0;
    const skipTermCooldown = force && safePage > 1;
    if (!skipTermCooldown && !searchInflightByTerm.has(termKey) && prevAt && Date.now() - prevAt < termCooldown) {
      const current = await offers();
      return {status: current.status, body: {...current.body, searchTerm: normalizedTerm, searchPage: safePage, cooldown: true, collection: lastCollectionSummary}};
    }
    const existing = searchInflightByTerm.get(termKey);
    if (existing) return existing;

    const searchPromise = (async () => {
      const startedAt = Date.now();
      try {
        const target = new URL(searchCollectUrl);
        target.searchParams.set('termo', normalizedTerm);
        target.searchParams.set('forcarAtualizacao', 'true');
        if (safePage > 1) target.searchParams.set('pagina', String(safePage));
        if (safeLimit) target.searchParams.set('limite', String(safeLimit));
        const headers = {Accept: 'application/json'};
        if (searchApiKey) headers['X-Internal-Api-Key'] = searchApiKey;
        const res = await fetchWithRetry(
          target.href,
          () => ({method: 'POST', headers, signal: AbortSignal.timeout(collectTimeoutMs)}),
          1,
        );
        if (!res.ok) throw Error('search HTTP ' + res.status);
        const payload = await res.json().catch(() => ({}));
        const summary = summarizeCollection(payload, Date.now() - startedAt);
        lastCollectionSummary = summary;
        console.info('Achô: busca ao vivo concluída —', JSON.stringify({
          termo: normalizedTerm,
          pagina: safePage,
          collected: summary.collected,
          approved: summary.approved,
          rejected: summary.rejected,
          storesOk: summary.storesOk,
        }));
        lastSearchByTerm.set(termKey, Date.now());
        cache = null;
        const latest = await offers({forceFresh: true});
        return {status: latest.status, body: {...latest.body, searchTerm: normalizedTerm, searchPage: safePage, collection: summary}};
      } catch (error) {
        console.error(`Achô: falha na busca ao vivo (${normalizedTerm}) —`, error.message);
        const current = await offers();
        if (current.status === 200) {
          return {status: 200, body: {...current.body, searchTerm: normalizedTerm, searchPage: safePage, collectError: error.message, collection: lastCollectionSummary}};
        }
        return {status: 502, body: {error: 'Não foi possível buscar produtos nas lojas no momento'}};
      } finally {
        searchInflightByTerm.delete(termKey);
      }
    })();
    searchInflightByTerm.set(termKey, searchPromise);
    return searchPromise;
  }

  const effectiveCooldown = force ? Math.min(collectCooldownMs, 15000) : collectCooldownMs;
  if (!collectInflight && lastCollectAt && Date.now() - lastCollectAt < effectiveCooldown) {
    const current = await offers();
    return {status: current.status, body: {...current.body, cooldown: true, collection: lastCollectionSummary}};
  }

  collectInflight ??= (async () => {
    const startedAt = Date.now();
    try {
      const target = new URL(searchCollectUrl);
      if (force) target.searchParams.set('forcarAtualizacao', 'true');
      const headers = {Accept: 'application/json'};
      if (searchApiKey) headers['X-Internal-Api-Key'] = searchApiKey;
      const res = await fetchWithRetry(
        target.href,
        () => ({method: 'POST', headers, signal: AbortSignal.timeout(collectTimeoutMs)}),
        1,
      );
      if (!res.ok) throw Error('search HTTP ' + res.status);
      const payload = await res.json().catch(() => ({}));
      lastCollectionSummary = summarizeCollection(payload, Date.now() - startedAt);
      console.info('Achô: coleta concluída —', JSON.stringify({
        collected: lastCollectionSummary.collected,
        approved: lastCollectionSummary.approved,
        rejected: lastCollectionSummary.rejected,
        storesOk: lastCollectionSummary.storesOk,
        storesTotal: lastCollectionSummary.storesTotal,
        stores: lastCollectionSummary.stores.map(s => `${s.retailer}:${s.status}(${s.returned})`),
      }));
      lastCollectAt = Date.now();
      cache = null;
      const latest = await offers({forceFresh: true});
      return {status: latest.status, body: {...latest.body, collection: lastCollectionSummary}};
    } catch (error) {
      console.error('Achô: falha ao acionar coleta em tempo real —', error.message);
      const current = await offers();
      if (current.status === 200) {
        return {status: 200, body: {...current.body, collectError: error.message, collection: lastCollectionSummary}};
      }
      return {status: 502, body: {error: 'Não foi possível coletar ofertas em tempo real no momento'}};
    } finally {
      collectInflight = null;
    }
  })();

  return collectInflight;
}

const ALLOWED_AMAZON_INPUT_HOSTS = new Set(['amazon.com.br', 'www.amazon.com.br', 'amzn.to', 'a.co']);
const AMAZON_SHORT_HOSTS = new Set(['a.co']);

async function expandShortAmazonUrl(shortUrl) {
  let current = safeLink(shortUrl);
  for (let hop = 0; hop < 3 && current; hop++) {
    const u = new URL(current);
    const host = u.hostname.toLowerCase();
    if (host === 'amazon.com.br' || host === 'www.amazon.com.br' || host === 'amzn.to') {
      return current;
    }
    if (!AMAZON_SHORT_HOSTS.has(host)) {
      return null;
    }
    let res = await fetch(current, {method: 'HEAD', redirect: 'manual', signal: AbortSignal.timeout(4000)});
    if (res.status === 405) {
      res = await fetch(current, {method: 'GET', redirect: 'manual', signal: AbortSignal.timeout(4000)});
    }
    const location = res.headers.get('location');
    if (!location) return null;
    const nextUrl = safeLink(new URL(location, current).href);
    if (!nextUrl) return null;
    const nextHost = new URL(nextUrl).hostname.toLowerCase();
    if (!ALLOWED_AMAZON_INPUT_HOSTS.has(nextHost)) return null;
    current = nextUrl;
    if (nextHost === 'amazon.com.br' || nextHost === 'www.amazon.com.br' || nextHost === 'amzn.to') {
      return current;
    }
  }
  return null;
}

async function resolveSiteStripeLink(rawInput) {
  const input = String(rawInput || '').trim();
  const classification = classifyAmazonInput(input);
  if (classification.kind === 'external_url') {
    return {status: 400, body: {ok: false, error: 'Cole um link oficial da Amazon Brasil (amazon.com.br ou a.co) ou digite o produto/ASIN.'}};
  }
  if (/^http:\/\//i.test(input)) {
    return {status: 400, body: {ok: false, error: 'Somente links HTTPS da Amazon Brasil são aceitos.'}};
  }

  let effectiveInput = input;
  let resolvedFromShortLink = false;
  if (isAmazonMobileShortLink(input)) {
    try {
      const expanded = await expandShortAmazonUrl(input);
      if (!expanded) {
        return {status: 422, body: {ok: false, error: 'Não foi possível expandir este link a.co automaticamente. Abra o produto no navegador e cole a URL amazon.com.br.'}};
      }
      effectiveInput = expanded;
      resolvedFromShortLink = true;
    } catch {
      return {status: 422, body: {ok: false, error: 'Tempo esgotado ao expandir o link a.co. Tente colar o link amazon.com.br diretamente.'}};
    }
  }

  const finalUrl = buildAmazonSiteStripeUrl(effectiveInput, serverAmazonTag);
  const asin = extractAmazonAsin(effectiveInput) || extractAmazonAsin(finalUrl);
  const finalClassification = classifyAmazonInput(effectiveInput);
  const label = finalClassification.kind === 'search' ? input : (asin ? `Produto Amazon ${asin}` : '');
  const share = buildAmazonSupportShareData(finalUrl, label);

  return {
    status: 200,
    body: {
      ok: true,
      kind: asin ? 'product' : finalClassification.kind,
      asin: asin || null,
      resolvedFromShortLink,
      url: finalUrl,
      shareText: share.text,
      whatsappUrl: share.whatsappUrl,
    },
  };
}

async function resolveAmazonGoRedirect(searchParams) {
  const shortcut = searchParams.get('shortcut');
  if (shortcut) {
    const found = amazonSiteStripeShortcuts(serverAmazonTag).find(s => s.id === shortcut);
    if (found) return {status: 302, location: found.url};
  }
  const input = (searchParams.get('input') ?? searchParams.get('q') ?? '').trim().slice(0, 600);
  if (!input) {
    return {status: 302, location: buildAmazonSiteStripeUrl('', serverAmazonTag)};
  }
  const resolved = await resolveSiteStripeLink(input);
  if (resolved.status !== 200 || !resolved.body?.url) {
    return {status: resolved.status || 400, error: resolved.body?.error || 'Entrada Amazon inválida'};
  }
  return {status: 302, location: resolved.body.url};
}

async function resolveShopeeGoRedirect(searchParams) {
  const shortcut = searchParams.get('shortcut');
  if (shortcut) {
    const found = shopeeSiteStripeShortcuts(serverShopeeAffiliateId, serverShopeeSubId).find(s => s.id === shortcut);
    if (found) return {status: 302, location: found.url};
  }
  const input = (searchParams.get('input') ?? searchParams.get('q') ?? '').trim().slice(0, 600);
  if (!input) {
    return {status: 302, location: buildShopeeSiteStripeUrl('', serverShopeeAffiliateId, serverShopeeSubId)};
  }
  const resolved = await resolveShopeeSiteStripeLink(input, {
    affiliateId: serverShopeeAffiliateId,
    subId: serverShopeeSubId,
  });
  if (resolved.status !== 200 || !resolved.body?.url) {
    return {status: resolved.status || 400, error: resolved.body?.error || 'Entrada Shopee inválida'};
  }
  return {status: 302, location: resolved.body.url};
}

const RATE_WINDOW_MS = 60_000;
const COLLECT_RATE_MAX = Math.max(1, Number(process.env.COLLECT_RATE_MAX ?? 25));
const LINK_RATE_MAX = Math.max(5, Number(process.env.LINK_RATE_MAX ?? 40));
const IMPORT_RATE_MAX = Math.max(1, Number(process.env.IMPORT_RATE_MAX ?? 30));

function createRateLimiter(maxPerWindow) {
  const buckets = new Map();
  return req => {
    const now = Date.now();
    if (buckets.size > 2000) buckets.clear();
    const xff = req.headers['x-forwarded-for'];
    const ip = (typeof xff === 'string' && xff.trim()) ? xff.split(',')[0].trim().slice(0, 64) : (req.socket?.remoteAddress || 'unknown');
    const cutoff = now - RATE_WINDOW_MS;
    const recent = (buckets.get(ip) || []).filter(ts => ts > cutoff);
    if (recent.length >= maxPerWindow) {
      buckets.set(ip, recent);
      return false;
    }
    recent.push(now);
    buckets.set(ip, recent);
    return true;
  };
}
const checkCollectRateLimit = createRateLimiter(COLLECT_RATE_MAX);
const checkLinkRateLimit = createRateLimiter(LINK_RATE_MAX);
const checkImportRateLimit = createRateLimiter(IMPORT_RATE_MAX);

const IMPORT_MAX_BYTES = 512 * 1024;
class PayloadTooLargeError extends Error {}
class InvalidJsonError extends Error {}

function constantTimeTokenEquals(expected, provided) {
  if (!expected || typeof provided !== 'string' || !provided) return false;
  const expectedBuf = Buffer.from(expected, 'utf8');
  const providedBuf = Buffer.from(provided, 'utf8');
  if (expectedBuf.length !== providedBuf.length) {
    timingSafeEqual(expectedBuf, expectedBuf);
    return false;
  }
  return timingSafeEqual(expectedBuf, providedBuf);
}

async function readJsonBody(req, maxBytes = 4096) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) throw new PayloadTooLargeError();
    chunks.push(chunk);
  }
  if (!chunks.length) return null;
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw new InvalidJsonError();
  }
}

async function readJsonParams(req) {
  try {
    const parsed = await readJsonBody(req, 4096);
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  } catch (error) {
    if (error instanceof PayloadTooLargeError) throw error;
    return {};
  }
}

const AMAZON_ASIN_RE = /^[A-Z0-9]{10}$/;

async function validateImportBatchRequest(req, res, upstreamUrl) {
  if (!shopeeImportToken) {
    res.writeHead(404);
    res.end('Não encontrado');
    return null;
  }
  if (!checkImportRateLimit(req)) {
    sendResponse(req, res, {
      status: 429,
      contentType: 'application/json',
      cacheControl: 'no-store',
      extraHeaders: {'Retry-After': '60'},
      body: JSON.stringify({ok: false, error: 'Muitas solicitações de importação. Tente novamente em instantes.'}),
    });
    return null;
  }
  const rawToken = req.headers['x-import-token'];
  const providedToken = (Array.isArray(rawToken) ? rawToken[0] : String(rawToken || '')).trim();
  if (!constantTimeTokenEquals(shopeeImportToken, providedToken)) {
    sendResponse(req, res, {
      status: 401,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({ok: false, error: 'Não autorizado'}),
    });
    return null;
  }
  let items;
  try {
    items = await readJsonBody(req, IMPORT_MAX_BYTES);
  } catch (error) {
    if (error instanceof InvalidJsonError) {
      sendResponse(req, res, {
        status: 400,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify({ok: false, error: 'JSON inválido'}),
      });
      return null;
    }
    throw error;
  }
  if (!Array.isArray(items) || items.length === 0 || items.length > 100) {
    sendResponse(req, res, {
      status: 400,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({ok: false, error: 'Envie um array JSON com 1 a 100 itens.'}),
    });
    return null;
  }
  if (!upstreamUrl) {
    sendResponse(req, res, {
      status: 503,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({ok: false, error: 'Serviço de busca não configurado'}),
    });
    return null;
  }
  return items;
}

function mapAmazonImportItem(item) {
  const asin = typeof item?.asin === 'string' ? item.asin.trim() : '';
  if (!AMAZON_ASIN_RE.test(asin)) return null;
  if (item?.inStock === false) return null;
  const title = typeof item?.title === 'string' ? item.title.trim().slice(0, 260) : '';
  if (!title) return null;
  const currentPrice = Number(item?.currentPrice);
  if (!Number.isFinite(currentPrice) || currentPrice < 0.01) return null;

  let originalPrice = null;
  if (item?.originalPrice !== null && item?.originalPrice !== undefined && item?.originalPrice !== '') {
    const parsedOriginal = Number(item.originalPrice);
    if (!Number.isFinite(parsedOriginal) || parsedOriginal <= currentPrice) return null;
    originalPrice = parsedOriginal;
  }

  const rawImage = typeof item?.imageUrl === 'string' ? item.imageUrl.trim() : '';
  let imageUrl = null;
  try {
    const u = new URL(rawImage);
    if (u.protocol === 'https:' && !u.username && !u.password && u.href.length <= 500) {
      imageUrl = u.href;
    }
  } catch {
    imageUrl = null;
  }
  if (!imageUrl) return null;

  // Ignora urlAffiliate recebida do cliente e reconstroi no servidor com RETAILER_AMAZON_PARTNER_TAG
  const affiliateUrl = `https://www.amazon.com.br/dp/${asin}?tag=${encodeURIComponent(serverAmazonTag)}`;
  const campaignTag = typeof item?.campaignTag === 'string' && item.campaignTag.trim()
    ? item.campaignTag.trim().slice(0, 40)
    : null;

  return {
    productUrlOrAsin: asin,
    affiliateUrl,
    title,
    currentPrice,
    ...(originalPrice !== null ? {originalPrice} : {}),
    imageUrl,
    ...(campaignTag ? {campaignTag} : {}),
    sendToFilter: true,
  };
}

async function handleShopeeImport(req, res) {
  const items = await validateImportBatchRequest(req, res, shopeeImportUpstreamUrl);
  if (!items) return;
  try {
    const headers = {'Content-Type': 'application/json', Accept: 'application/json'};
    if (searchApiKey) headers['X-Internal-Api-Key'] = searchApiKey;
    const upstreamRes = await fetchWithRetry(
      shopeeImportUpstreamUrl,
      () => ({
        method: 'POST',
        headers,
        body: JSON.stringify(items),
        signal: AbortSignal.timeout(collectTimeoutMs),
      }),
      1,
    );
    const payload = await upstreamRes.json().catch(() => ({}));
    if (!upstreamRes.ok) {
      const status = upstreamRes.status === 400 || upstreamRes.status === 422 ? upstreamRes.status : 502;
      return sendResponse(req, res, {
        status,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify({ok: false, error: 'Falha ao importar lote na API de busca'}),
      });
    }
    cache = null;
    const fd = payload?.filterDispatch && typeof payload.filterDispatch === 'object' ? payload.filterDispatch : null;
    return sendResponse(req, res, {
      status: 200,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({
        accepted: Number(payload?.accepted ?? 0),
        rejected: Number(payload?.rejected ?? 0),
        filterDispatch: fd ? {
          status: fd.status ?? null,
          approvedCount: fd.approvedCount ?? null,
          rejectedCount: fd.rejectedCount ?? null,
        } : null,
      }),
    });
  } catch (error) {
    console.error('Achô: falha ao repassar importação Shopee —', error.message);
    return sendResponse(req, res, {
      status: 502,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({ok: false, error: 'Serviço de busca indisponível no momento'}),
    });
  }
}

async function handleAmazonImport(req, res) {
  const items = await validateImportBatchRequest(req, res, amazonImportUpstreamUrl);
  if (!items) return;
  const mapped = [];
  let rejected = 0;
  for (const item of items) {
    const dto = mapAmazonImportItem(item);
    if (dto) mapped.push(dto);
    else rejected++;
  }

  let accepted = 0;
  let upstreamFailures = 0;
  let approvedCount = 0;
  let rejectedCount = 0;
  let dispatchStatus = null;
  const headers = {'Content-Type': 'application/json', Accept: 'application/json'};
  if (searchApiKey) headers['X-Internal-Api-Key'] = searchApiKey;

  const concurrency = Math.min(5, mapped.length);
  let cursor = 0;
  const workers = Array.from({length: concurrency}, async () => {
    while (cursor < mapped.length) {
      const dto = mapped[cursor++];
      try {
        const upstreamRes = await fetchWithRetry(
          amazonImportUpstreamUrl,
          () => ({
            method: 'POST',
            headers,
            body: JSON.stringify(dto),
            signal: AbortSignal.timeout(collectTimeoutMs),
          }),
          1,
        );
        const payload = await upstreamRes.json().catch(() => ({}));
        if (upstreamRes.ok) {
          accepted++;
          const fd = payload?.filterDispatch && typeof payload.filterDispatch === 'object' ? payload.filterDispatch : null;
          if (fd) {
            if (fd.status) dispatchStatus = fd.status;
            approvedCount += Number(fd.approvedCount ?? 0);
            rejectedCount += Number(fd.rejectedCount ?? 0);
          }
        } else if (upstreamRes.status === 400 || upstreamRes.status === 422) {
          rejected++;
        } else {
          upstreamFailures++;
        }
      } catch (error) {
        upstreamFailures++;
        console.error('Achô: falha ao repassar item Amazon SiteStripe —', error.message);
      }
    }
  });
  await Promise.all(workers);

  if (accepted === 0 && upstreamFailures > 0) {
    return sendResponse(req, res, {
      status: 502,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({ok: false, error: 'Serviço de busca indisponível no momento'}),
    });
  }
  if (accepted > 0) cache = null;
  return sendResponse(req, res, {
    status: 200,
    contentType: 'application/json',
    cacheControl: 'no-store',
    body: JSON.stringify({
      accepted,
      rejected: rejected + upstreamFailures,
      filterDispatch: {
        status: accepted === 0 ? 'SKIPPED_EMPTY' : (dispatchStatus ?? 'SENT'),
        approvedCount,
        rejectedCount,
      },
    }),
  });
}

const IMG_PROXY_MAX_BYTES = 4 * 1024 * 1024;
function isAllowedShopeeProxyImageUrl(rawUrl) {
  const safe = safeLink(String(rawUrl || '').trim());
  if (!safe) return null;
  try {
    const u = new URL(safe);
    const host = u.hostname.toLowerCase();
    if (u.protocol !== 'https:' || u.username || u.password || isBlockedSsrfHost(host)) return null;
    if (host === 'susercontent.com' || host.endsWith('.susercontent.com') || host === 'cf.shopee.com.br' || host === 'cf.shopee.sg') {
      return u.href;
    }
    return null;
  } catch {
    return null;
  }
}

async function handleImageProxy(req, res, targetRaw) {
  if (!checkLinkRateLimit(req)) {
    return sendResponse(req, res, {
      status: 429,
      contentType: 'application/json',
      cacheControl: 'no-store',
      extraHeaders: {'Retry-After': '60'},
      body: JSON.stringify({error: 'Muitas requisições de imagem.'}),
    });
  }
  const targetUrl = isAllowedShopeeProxyImageUrl(targetRaw);
  if (!targetUrl) {
    return sendResponse(req, res, {
      status: 400,
      contentType: 'application/json',
      cacheControl: 'no-store',
      body: JSON.stringify({error: 'URL de imagem não permitida'}),
    });
  }
  try {
    const upstream = await fetch(targetUrl, {
      redirect: 'error',
      headers: {'User-Agent': 'Mozilla/5.0', Accept: 'image/*'},
      signal: AbortSignal.timeout(6000),
    });
    if (!upstream.ok) {
      res.writeHead(502, {'Cache-Control': 'no-store'});
      return res.end();
    }
    const rawCt = String(upstream.headers.get('content-type') || '');
    const cleanCt = rawCt.split(';')[0].trim().toLowerCase();
    if (!cleanCt.startsWith('image/')) {
      res.writeHead(502, {'Cache-Control': 'no-store'});
      return res.end();
    }
    const contentLen = Number(upstream.headers.get('content-length') || 0);
    if (contentLen > IMG_PROXY_MAX_BYTES) {
      res.writeHead(502, {'Cache-Control': 'no-store'});
      return res.end();
    }
    const buf = Buffer.from(await upstream.arrayBuffer());
    if (!buf.length || buf.length > IMG_PROXY_MAX_BYTES) {
      res.writeHead(502, {'Cache-Control': 'no-store'});
      return res.end();
    }
    res.writeHead(200, {
      'Content-Type': cleanCt,
      'Content-Length': String(buf.length),
      'Cache-Control': 'public, max-age=86400',
    });
    return res.end(buf);
  } catch {
    res.writeHead(502, {'Cache-Control': 'no-store'});
    return res.end();
  }
}

function sendResponse(req, res, {status = 200, contentType, cacheControl, body, extraHeaders = {}}) {
  const raw = Buffer.isBuffer(body) ? body : Buffer.from(String(body), 'utf8');
  const acceptEncoding = String(req.headers['accept-encoding'] || '');
  const canGzip = Boolean(contentType && COMPRESSIBLE_MIME.test(contentType) && raw.length >= 256 && /\bgzip\b/i.test(acceptEncoding));
  const payload = canGzip ? gzipSync(raw, {level: 6}) : raw;
  const headers = {
    ...(contentType ? {'Content-Type': contentType} : {}),
    ...(cacheControl ? {'Cache-Control': cacheControl} : {}),
    ...(canGzip ? {'Content-Encoding': 'gzip', 'Vary': 'Accept-Encoding'} : {}),
    'Content-Length': String(payload.length),
    ...extraHeaders,
  };
  res.writeHead(status, headers);
  res.end(payload);
}

const server = http.createServer(async (req, res) => {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Permissions-Policy', 'camera=(), microphone=(), geolocation=()');
  res.setHeader('Content-Security-Policy', csp);
  const url = new URL(req.url, 'http://localhost');
  const path = url.pathname;
  try {
    if (req.method === 'POST' && path === '/api/collect') {
      if (!checkCollectRateLimit(req)) {
        return sendResponse(req, res, {
          status: 429,
          contentType: 'application/json',
          cacheControl: 'no-store',
          extraHeaders: {'Retry-After': '60'},
          body: JSON.stringify({error: 'Muitas solicitações de atualização em sequência. Tente novamente em instantes.'}),
        });
      }
      const bodyParams = await readJsonParams(req);
      const termo = String(url.searchParams.get('termo') || bodyParams.termo || '').trim().slice(0, 80);
      const force = url.searchParams.get('force') === '1' || url.searchParams.get('force') === 'true' || bodyParams.force === true;
      const pagina = url.searchParams.get('pagina') ?? bodyParams.pagina ?? 1;
      const limite = url.searchParams.get('limite') ?? bodyParams.limite ?? null;
      const {status, body} = await runCollect({termo, force, pagina, limite});
      return sendResponse(req, res, {
        status,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify(body),
      });
    }
    if (req.method === 'POST' && path === '/api/amazon/sitestripe-link') {
      if (!checkLinkRateLimit(req)) {
        return sendResponse(req, res, {
          status: 429,
          contentType: 'application/json',
          cacheControl: 'no-store',
          extraHeaders: {'Retry-After': '60'},
          body: JSON.stringify({error: 'Muitas solicitações. Tente novamente em instantes.'}),
        });
      }
      const bodyParams = await readJsonParams(req);
      const rawInput = String(bodyParams.input ?? url.searchParams.get('input') ?? '').trim().slice(0, 600);
      const {status, body} = await resolveSiteStripeLink(rawInput);
      return sendResponse(req, res, {
        status,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify(body),
      });
    }
    if (req.method === 'POST' && path === '/api/shopee/sitestripe-link') {
      if (!checkLinkRateLimit(req)) {
        return sendResponse(req, res, {
          status: 429,
          contentType: 'application/json',
          cacheControl: 'no-store',
          extraHeaders: {'Retry-After': '60'},
          body: JSON.stringify({error: 'Muitas solicitações. Tente novamente em instantes.'}),
        });
      }
      const bodyParams = await readJsonParams(req);
      const rawInput = String(bodyParams.input ?? url.searchParams.get('input') ?? '').trim().slice(0, 600);
      const {status, body} = await resolveShopeeSiteStripeLink(rawInput, {
        affiliateId: serverShopeeAffiliateId,
        subId: serverShopeeSubId,
      });
      return sendResponse(req, res, {
        status,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify(body),
      });
    }
    if (req.method === 'POST' && path === '/api/shopee/import') {
      return await handleShopeeImport(req, res);
    }
    if (req.method === 'POST' && path === '/api/amazon/import') {
      return await handleAmazonImport(req, res);
    }
    if (req.method === 'POST' && path === '/api/shopee/validate-link') {
      if (!checkLinkRateLimit(req)) {
        return sendResponse(req, res, {
          status: 429,
          contentType: 'application/json',
          cacheControl: 'no-store',
          extraHeaders: {'Retry-After': '60'},
          body: JSON.stringify({error: 'Muitas solicitações. Tente novamente em instantes.'}),
        });
      }
      const bodyParams = await readJsonParams(req);
      const rawInput = String(bodyParams.input ?? url.searchParams.get('input') ?? '').trim().slice(0, 600);
      const {status, body} = await validateShopeeLink(rawInput);
      return sendResponse(req, res, {
        status,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify(body),
      });
    }
    if (req.method !== 'GET') { res.writeHead(405); return res.end(); }
    if (path === '/api/img-proxy') {
      return await handleImageProxy(req, res, url.searchParams.get('url'));
    }
    if (path === '/api/amazon/go') {
      const go = await resolveAmazonGoRedirect(url.searchParams);
      if (go.status === 302 && go.location) {
        res.writeHead(302, {'Location': go.location, 'Cache-Control': 'no-store'});
        return res.end();
      }
      return sendResponse(req, res, {
        status: go.status || 400,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify({ok: false, error: go.error || 'Entrada inválida'}),
      });
    }
    if (path === '/api/shopee/go') {
      const go = await resolveShopeeGoRedirect(url.searchParams);
      if (go.status === 302 && go.location) {
        res.writeHead(302, {'Location': go.location, 'Cache-Control': 'no-store'});
        return res.end();
      }
      return sendResponse(req, res, {
        status: go.status || 400,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify({ok: false, error: go.error || 'Entrada inválida'}),
      });
    }
    if (path === '/health') {
      return sendResponse(req, res, {
        status: 200,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify({
          status: 'UP',
          mode: (directDb.enabled || base) ? 'live' : 'demo',
          fastDbConnected: directDb.enabled,
          searchConnected: Boolean(searchCollectUrl),
          freshnessHours,
          amazon: publicAmazonConfig,
          shopee: publicShopeeConfig,
          refreshPolicy: {
            onLoad: true,
            intervalMinutes: Math.round(autoCollectIntervalMs / 60000),
            lastCollectAt: lastCollectAt ? new Date(lastCollectAt).toISOString() : null,
          },
        }),
      });
    }
    if (path === '/api/offers') {
      const {status, body} = await offers({searchParams: url.searchParams});
      if (searchCollectUrl && !collectInflight && (!lastCollectAt || Date.now() - lastCollectAt >= autoCollectIntervalMs)) {
        void runCollect({force: true}); // se requisitado após 30 min sem atualização, reabastece em segundo plano
      }
      return sendResponse(req, res, {
        status,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify(body),
      });
    }
    const file = routes[path] || (/^\/images\/[a-z0-9-]+\.(webp|svg|png)$/.test(path) ? path.slice(1) : null);
    if (!file) { res.writeHead(404); return res.end('Não encontrado'); }
    const content = await readFile(new URL('./public/' + file, import.meta.url));
    return sendResponse(req, res, {
      status: 200,
      contentType: types[file.split('.').pop()],
      cacheControl: file === 'index.html' ? 'no-cache' : 'public, max-age=3600',
      body: content,
    });
  } catch (error) {
    if (error instanceof PayloadTooLargeError) {
      return sendResponse(req, res, {
        status: 413,
        contentType: 'application/json',
        cacheControl: 'no-store',
        body: JSON.stringify({error: 'Corpo da requisição excede o limite permitido'}),
      });
    }
    if (error.code !== 'ENOENT') {
      console.error('Achô: erro interno HTTP —', error);
    }
    res.writeHead(error.code === 'ENOENT' ? 404 : 500);
    res.end(error.code === 'ENOENT' ? 'Não encontrado' : 'Erro interno');
  }
});

server.requestTimeout = 65000;
server.headersTimeout = 10000;
server.keepAliveTimeout = 5000;

server.listen(Number(process.env.PORT || 3000), () => {
  const srcLabel = directDb.enabled ? ' (DB 24h direto)' : (base ? ' (API: ' + base + ')' : ' (modo demonstração)');
  console.log('Achô: http://localhost:' + (process.env.PORT || 3000) + srcLabel);
});
