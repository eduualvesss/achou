import http from 'node:http';
import {readFile} from 'node:fs/promises';
import {gzipSync} from 'node:zlib';
import {demoSnapshot} from './src/demo.mjs';
import {normalizeOffers} from './src/adapter.mjs';
import {resolveUpstreamConfig} from './src/upstream.mjs';
import {createDirectOffersReader} from './src/db.mjs';
import {
  DEFAULT_AMAZON_TAG,
  buildAmazonSiteStripeUrl,
  buildAmazonSupportShareData,
  classifyAmazonInput,
  extractAmazonAsin,
  isAmazonMobileShortLink,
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

const directDb = createDirectOffersReader(process.env);
const cacheMs = Math.max(0, Number(process.env.CACHE_MS ?? 30000)); // evita polling excessivo mantendo dados frescos
const staleMaxMs = Math.max(cacheMs, Number(process.env.STALE_MAX_MS ?? 900000)); // 15 min stale-while-revalidate

const routes = {'/': 'index.html', '/app.js': 'app.js', '/domain.js': 'domain.js', '/style.css': 'style.css'};
const types = {html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8', css: 'text/css; charset=utf-8', svg: 'image/svg+xml', webp: 'image/webp', png: 'image/png'};
const COMPRESSIBLE_MIME = /^(application\/json|text\/|image\/svg\+xml)/;
const csp = "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' https:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'";

function resolveAmazonConfig(env = process.env) {
  const rawTag = (env.AMAZON_ASSOCIATE_TAG || env.RETAILER_AMAZON_PARTNER_TAG || DEFAULT_AMAZON_TAG).trim();
  const partnerTag = /^[a-zA-Z0-9_-]{3,40}$/.test(rawTag) ? rawTag : DEFAULT_AMAZON_TAG;
  const qs = `tag=${encodeURIComponent(partnerTag)}&linkCode=ll1&language=pt_BR`;
  return {
    enabled: true,
    shareEnabled: true,
    partnerTag,
    searchBaseUrl: 'https://www.amazon.com.br/s',
    dealsUrl: `https://www.amazon.com.br/gp/goldbox?${qs}`,
    bestSellersUrl: `https://www.amazon.com.br/gp/bestsellers?${qs}`,
  };
}
const amazonConfig = resolveAmazonConfig(process.env);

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
  const rows = await directDb.fetchApprovedOffers(200);
  if (!Array.isArray(rows)) return null;
  const result = normalizeOffers(rows, fetchedAt);
  if (!result) throw Error('contrato: resposta direta do banco inválida');
  return {status: 200, body: {mode: 'live', source: 'direct-db', fetchedAt, amazon: amazonConfig, ...result}};
}

async function fetchUpstream() {
  const fetchedAt = new Date().toISOString();
  const headers = {Accept: 'application/json'};
  if (apiKey) headers['X-Internal-Api-Key'] = apiKey;
  const response = await fetchWithRetry(
    base,
    () => ({signal: AbortSignal.timeout(timeoutMs), headers}),
    2,
  );
  if (!response.ok) throw Error('upstream HTTP ' + response.status);
  const result = normalizeOffers(await response.json(), fetchedAt);
  if (!result) throw Error('contrato: nenhuma lista de ofertas na resposta');
  if (result.rejected) console.warn(`Achô: ${result.rejected} registro(s) ignorado(s) por dados incompletos ou inválidos.`);
  if (!result.offers.length && result.rejected) throw Error('contrato: nenhum registro válido');
  return {status: 200, body: {mode: 'live', source: 'api-filtros', fetchedAt, amazon: amazonConfig, ...result}};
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
        lastGoodResponse = value;
        return value;
      }
    } catch (error) {
      console.error('Achô: falha ao carregar ofertas ao vivo —', error.message);
    }
    if (lastGoodResponse) {
      return {status: 200, body: {...lastGoodResponse.body, stale: true}};
    }
    return {status: 502, body: {error: 'API indisponível ou contrato incompatível'}};
  })();
  try {
    return await inflight;
  } finally {
    inflight = null;
  }
}

async function offers({forceFresh = false} = {}) {
  if (!directDb.enabled && !base) {
    return {status: 200, body: {mode: 'demo', fetchedAt: new Date().toISOString(), rejected: 0, blocked: 0, amazon: amazonConfig, offers: demoSnapshot()}};
  }
  const age = cache ? Date.now() - cache.at : Infinity;
  if (!forceFresh && age < cacheMs) {
    return cache.value;
  }
  if (!forceFresh && cache && age < staleMaxMs) {
    void refreshOffers(); // stale-while-revalidate: entrega cache imediato e revalida em segundo plano
    return cache.value;
  }
  return refreshOffers();
}

let collectInflight = null;
let lastCollectAt = 0;
let lastCollectionSummary = null;

function summarizeCollection(payload, durationMs) {
  const statuses = Array.isArray(payload?.storeStatuses) ? payload.storeStatuses : [];
  return {
    collected: Number(payload?.totalReturned ?? payload?.offers?.length ?? 0),
    approved: payload?.filterDispatch?.approvedCount ?? null,
    rejected: payload?.filterDispatch?.rejectedCount ?? null,
    dispatchStatus: payload?.filterDispatch?.status ?? null,
    storesOk: statuses.filter(s => s.status === 'SUCCESS').length,
    storesTotal: statuses.length,
    durationMs,
  };
}

async function runCollect({termo = '', force = false} = {}) {
  if (!searchCollectUrl) {
    const current = await offers();
    return {status: current.status, body: {...current.body, skipped: true}};
  }
  const effectiveCooldown = (force || termo) ? Math.min(collectCooldownMs, 15000) : collectCooldownMs;
  if (!collectInflight && lastCollectAt && Date.now() - lastCollectAt < effectiveCooldown) {
    const current = await offers();
    return {status: current.status, body: {...current.body, cooldown: true, collection: lastCollectionSummary}};
  }

  collectInflight ??= (async () => {
    const startedAt = Date.now();
    try {
      const target = new URL(searchCollectUrl);
      if (termo) target.searchParams.set('termo', termo);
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

  const finalUrl = buildAmazonSiteStripeUrl(effectiveInput, amazonConfig.partnerTag);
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
      partnerTag: amazonConfig.partnerTag,
      url: finalUrl,
      shareText: share.text,
      whatsappUrl: share.whatsappUrl,
    },
  };
}

const RATE_WINDOW_MS = 60_000;
const COLLECT_RATE_MAX = Math.max(1, Number(process.env.COLLECT_RATE_MAX ?? 15));
const LINK_RATE_MAX = Math.max(5, Number(process.env.LINK_RATE_MAX ?? 40));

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

class PayloadTooLargeError extends Error {}

async function readJsonParams(req) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > 4096) throw new PayloadTooLargeError();
    chunks.push(chunk);
  }
  if (!chunks.length) return {};
  try {
    const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  } catch {
    return {};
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
      const {status, body} = await runCollect({termo, force});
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
    if (req.method !== 'GET') { res.writeHead(405); return res.end(); }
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
          amazon: amazonConfig,
          refreshPolicy: {
            onLoad: true,
            intervalMinutes: Math.round(autoCollectIntervalMs / 60000),
            lastCollectAt: lastCollectAt ? new Date(lastCollectAt).toISOString() : null,
          },
        }),
      });
    }
    if (path === '/api/offers') {
      const {status, body} = await offers();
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
