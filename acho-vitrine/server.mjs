import http from 'node:http';
import {readFile} from 'node:fs/promises';
import {demoSnapshot} from './src/demo.mjs';
import {normalizeOffers} from './src/adapter.mjs';
import {resolveUpstreamConfig} from './src/upstream.mjs';

const {
  upstreamUrl: base,
  searchCollectUrl,
  apiKey,
  searchApiKey,
  timeoutMs,
  collectTimeoutMs,
  collectCooldownMs,
} = resolveUpstreamConfig(process.env); // X-Internal-Api-Key das APIs internas (fica só no servidor)
const cacheMs = Math.max(0, Number(process.env.CACHE_MS ?? 20000)); // protege os conectores do polling dos navegadores
const routes = {'/': 'index.html', '/app.js': 'app.js', '/domain.js': 'domain.js', '/style.css': 'style.css'};
const types = {html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8', css: 'text/css; charset=utf-8', svg: 'image/svg+xml', webp: 'image/webp', png: 'image/png'};
const DEFAULT_AMAZON_TAG = 'achoupromo0f-20';

function resolveAmazonConfig(env = process.env) {
  const rawTag = (env.AMAZON_ASSOCIATE_TAG || env.RETAILER_AMAZON_PARTNER_TAG || DEFAULT_AMAZON_TAG).trim();
  const partnerTag = /^[a-zA-Z0-9_-]{3,40}$/.test(rawTag) ? rawTag : DEFAULT_AMAZON_TAG;
  return {
    enabled: true,
    shareEnabled: true,
    partnerTag,
    searchBaseUrl: 'https://www.amazon.com.br/s',
    dealsUrl: `https://www.amazon.com.br/gp/goldbox?tag=${encodeURIComponent(partnerTag)}`,
    bestSellersUrl: `https://www.amazon.com.br/gp/bestsellers?tag=${encodeURIComponent(partnerTag)}`,
  };
}
const amazonConfig = resolveAmazonConfig(process.env);
const csp = "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' https:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'";

const RETRY_STATUSES = new Set([502, 503, 504]);
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function isRetryableColdStart(response) {
  if (RETRY_STATUSES.has(response.status)) return true;
  if (response.status === 500 && typeof response.clone === 'function') {
    try {
      const snippet = await response.clone().text();
      return snippet.includes('FUNCTION_INVOCATION_FAILED');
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
    await sleep(2500);
  }
  throw lastError;
}

async function fetchUpstream() {
  const fetchedAt = new Date().toISOString();
  try {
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
    return {status: 200, body: {mode: 'live', fetchedAt, amazon: amazonConfig, ...result}};
  } catch (error) {
    console.error('Achô: falha ao consultar API_URL —', error.message);
    return {status: 502, body: {error: 'API indisponível ou contrato incompatível'}};
  }
}

let cache = null, inflight = null;
async function offers() {
  if (!base) return {status: 200, body: {mode: 'demo', fetchedAt: new Date().toISOString(), rejected: 0, blocked: 0, amazon: amazonConfig, offers: demoSnapshot()}};
  if (cache && Date.now() - cache.at < cacheMs) return cache.value;
  inflight ??= fetchUpstream().then(value => {
    inflight = null;
    cache = value.status === 200 ? {at: Date.now(), value} : null;
    return value;
  });
  return inflight;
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
  const effectiveCooldown = (force || termo) ? Math.min(collectCooldownMs, 20000) : collectCooldownMs;
  if (!collectInflight && lastCollectAt && Date.now() - lastCollectAt < effectiveCooldown) {
    const current = await offers();
    return {status: current.status, body: {...current.body, cooldown: true, collection: lastCollectionSummary}};
  }

  collectInflight ??= (async () => {
    const startedAt = Date.now();
    try {
      const target = new URL(searchCollectUrl);
      if (termo) target.searchParams.set('termo', termo);
      const headers = {Accept: 'application/json'};
      if (searchApiKey) headers['X-Internal-Api-Key'] = searchApiKey;
      const res = await fetchWithRetry(
        target.href,
        () => ({method: 'POST', headers, signal: AbortSignal.timeout(collectTimeoutMs)}),
        2,
      );
      if (!res.ok) throw Error('search HTTP ' + res.status);
      const payload = await res.json().catch(() => ({}));
      lastCollectionSummary = summarizeCollection(payload, Date.now() - startedAt);
      lastCollectAt = Date.now();
      cache = null;
      const latest = await offers();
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

const COLLECT_RATE_WINDOW_MS = 60_000;
const COLLECT_RATE_MAX = Math.max(1, Number(process.env.COLLECT_RATE_MAX ?? 15));
const collectRateBuckets = new Map();

function getClientIp(req) {
  const xff = req.headers['x-forwarded-for'];
  if (typeof xff === 'string' && xff.trim()) {
    return xff.split(',')[0].trim().slice(0, 64);
  }
  return req.socket?.remoteAddress || 'unknown';
}

function checkCollectRateLimit(req) {
  const now = Date.now();
  if (collectRateBuckets.size > 2000) collectRateBuckets.clear();
  const ip = getClientIp(req);
  const cutoff = now - COLLECT_RATE_WINDOW_MS;
  const recent = (collectRateBuckets.get(ip) || []).filter(ts => ts > cutoff);
  if (recent.length >= COLLECT_RATE_MAX) {
    collectRateBuckets.set(ip, recent);
    return false;
  }
  recent.push(now);
  collectRateBuckets.set(ip, recent);
  return true;
}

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
        res.writeHead(429, {'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'Retry-After': '60'});
        return res.end(JSON.stringify({error: 'Muitas solicitações de atualização em sequência. Tente novamente em instantes.'}));
      }
      const bodyParams = await readJsonParams(req);
      const termo = String(url.searchParams.get('termo') || bodyParams.termo || '').trim().slice(0, 80);
      const force = url.searchParams.get('force') === '1' || url.searchParams.get('force') === 'true' || bodyParams.force === true;
      const {status, body} = await runCollect({termo, force});
      res.writeHead(status, {'Content-Type': 'application/json', 'Cache-Control': 'no-store'});
      return res.end(JSON.stringify(body));
    }
    if (req.method !== 'GET') { res.writeHead(405); return res.end(); }
    if (path === '/health') {
      res.writeHead(200, {'Content-Type': 'application/json', 'Cache-Control': 'no-store'});
      return res.end(JSON.stringify({status: 'UP', mode: base ? 'live' : 'demo', searchConnected: Boolean(searchCollectUrl), amazon: amazonConfig}));
    }
    if (path === '/api/offers') {
      const {status, body} = await offers();
      res.writeHead(status, {'Content-Type': 'application/json', 'Cache-Control': 'no-store'});
      return res.end(JSON.stringify(body));
    }
    const file = routes[path] || (/^\/images\/[a-z0-9-]+\.(webp|svg|png)$/.test(path) ? path.slice(1) : null);
    if (!file) { res.writeHead(404); return res.end('Não encontrado'); }
    const body = await readFile(new URL('./public/' + file, import.meta.url));
    res.setHeader('Content-Type', types[file.split('.').pop()]);
    res.setHeader('Cache-Control', file === 'index.html' ? 'no-cache' : 'public, max-age=3600');
    res.end(body);
  } catch (error) {
    if (error instanceof PayloadTooLargeError) {
      res.writeHead(413, {'Content-Type': 'application/json', 'Cache-Control': 'no-store'});
      return res.end(JSON.stringify({error: 'Corpo da requisição excede o limite permitido'}));
    }
    res.writeHead(error.code === 'ENOENT' ? 404 : 500);
    res.end(error.code === 'ENOENT' ? 'Não encontrado' : 'Erro interno');
  }
});

server.requestTimeout = 15000;
server.headersTimeout = 10000;
server.keepAliveTimeout = 5000;

server.listen(Number(process.env.PORT || 3000), () => console.log('Achô: http://localhost:' + (process.env.PORT || 3000) + (base ? ' (API: ' + base + ')' : ' (modo demonstração)')));
