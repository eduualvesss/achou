import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import {spawn} from 'node:child_process';

function listenEphemeral(server) {
  return new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve(server.address().port)));
}

test('server.mjs aplica headers de seguranca, forwards X-Internal-Api-Key, 413 e rate limit 429', async () => {
  let receivedSearchKey = null;
  let lastCollectUrl = '';
  const sampleOffers = [
    {
      id: 'off-1',
      retailer: 'AMAZON',
      externalId: 'B09B8VGCR8',
      connectorSource: 'AMAZON_SITESTRIPE',
      dataSourceMode: 'REAL',
      title: 'Echo Dot 5a Geracao',
      urlOriginal: 'https://www.amazon.com.br/dp/B09B8VGCR8',
      urlAffiliate: 'https://www.amazon.com.br/dp/B09B8VGCR8?tag=segredo-tag-20&linkCode=ll1&language=pt_BR',
      canonicalCategory: 'tecnologia',
      currentPrice: 349.0,
      originalPrice: 499.0,
      freeShipping: true,
      couponCode: 'ECHO15',
      inStock: true,
      qualityScore: 88,
      filterStatus: 'APPROVED',
      createdAt: new Date(Date.now() - 2 * 3600000).toISOString(),
      updatedAt: new Date(Date.now() - 3600000).toISOString(),
      expiresAt: new Date(Date.now() + 24 * 3600000).toISOString(),
    },
    {
      id: 'off-2',
      retailer: 'KABUM',
      externalId: 'KBM-100',
      connectorSource: 'KABUM_PUBLIC_CATALOG',
      dataSourceMode: 'REAL',
      title: 'SSD Kingston NV3 1TB',
      urlOriginal: 'https://www.kabum.com.br/produto/100',
      urlAffiliate: 'https://www.kabum.com.br/produto/100?utm_source=acho',
      canonicalCategory: 'informatica',
      currentPrice: 499.0,
      originalPrice: 699.0,
      freeShipping: false,
      inStock: true,
      qualityScore: 92,
      filterStatus: 'APPROVED',
      createdAt: new Date(Date.now() - 72 * 3600000).toISOString(),
      updatedAt: new Date(Date.now() - 1800000).toISOString(),
      expiresAt: new Date(Date.now() + 24 * 3600000).toISOString(),
    },
    {
      id: 'off-shp-expired',
      retailer: 'SHOPEE',
      externalId: '18699254225',
      connectorSource: 'SHOPEE_CURATED',
      dataSourceMode: 'REAL',
      title: 'Oferta Shopee Vencida',
      urlOriginal: 'https://shopee.com.br/product/1242044379/18699254225',
      urlAffiliate: 'https://s.shopee.com.br/3VmSFnOUcg',
      canonicalCategory: 'esporte-e-lazer',
      currentPrice: 39.9,
      originalPrice: 74.9,
      inStock: true,
      qualityScore: 85,
      filterStatus: 'APPROVED',
      createdAt: new Date(Date.now() - 36 * 3600000).toISOString(),
      updatedAt: new Date(Date.now() - 36 * 3600000).toISOString(),
      expiresAt: new Date(Date.now() - 60000).toISOString(),
    },
  ];
  const mockApi = http.createServer((req, res) => {
    if (req.url.startsWith('/ofertas/coletar-e-filtrar')) {
      receivedSearchKey = req.headers['x-internal-api-key'] || null;
      lastCollectUrl = req.url;
      res.writeHead(200, {'Content-Type': 'application/json'});
      return res.end(JSON.stringify({totalReturned: 2, storeStatuses: [{retailer: 'AMAZON', status: 'SUCCESS', offersReturned: 1, latencyMs: 50, message: null}], filterDispatch: {status: 'SENT', approvedCount: 2, rejectedCount: 0}}));
    }
    res.writeHead(200, {'Content-Type': 'application/json'});
    res.end(JSON.stringify({content: sampleOffers}));
  });

  const apiPort = await listenEphemeral(mockApi);
  const vitrinePort = apiPort + 1000;
  const proc = spawn(process.execPath, ['server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      PORT: String(vitrinePort),
      API_URL: `http://127.0.0.1:${apiPort}/api/v1/filter/offers`,
      SEARCH_API_URL: `http://127.0.0.1:${apiPort}/ofertas/coletar-e-filtrar`,
      API_KEY: 'chave-teste-vitrine',
      SEARCH_API_KEY: 'chave-teste-busca',
      RETAILER_AMAZON_PARTNER_TAG: 'segredo-tag-20',
      RETAILER_SHOPEE_AFFILIATE_ID: '99887766554',
      RETAILER_SHOPEE_SUB_ID: 'subteste',
      COLLECT_COOLDOWN_MS: '0',
      COLLECT_RATE_MAX: '2',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('timeout starting server.mjs')), 5000);
      proc.stdout.on('data', chunk => {
        if (String(chunk).includes('Achô:')) {
          clearTimeout(timer);
          resolve();
        }
      });
      proc.on('exit', code => {
        clearTimeout(timer);
        reject(new Error('server.mjs saiu com codigo ' + code));
      });
    });

    const root = await fetch(`http://127.0.0.1:${vitrinePort}/`);
    assert.equal(root.status, 200);
    assert.equal(root.headers.get('x-frame-options'), 'DENY');
    assert.equal(root.headers.get('permissions-policy'), 'camera=(), microphone=(), geolocation=()');
    assert.equal(root.headers.get('cache-control'), 'no-cache');

    const rootBody = await root.text();
    assert.equal(rootBody.includes('achoupromo0f-20'), false, 'HTML não deve expor tag Amazon');
    assert.equal(rootBody.includes('segredo-tag-20'), false, 'HTML não deve expor partnerTag');
    assert.equal(rootBody.includes('achovitrine'), false, 'HTML não deve expor subId Shopee');
    assert.equal(rootBody.includes('18334641346'), false, 'HTML não deve expor affiliateId Shopee padrão');
    assert.equal(rootBody.includes('99887766554'), false, 'HTML não deve expor affiliateId Shopee configurado');
    assert.equal(rootBody.includes('subteste'), false, 'HTML não deve expor subId Shopee configurado');

    const asset = await fetch(`http://127.0.0.1:${vitrinePort}/images/logo.svg`);
    assert.equal(asset.status, 200);
    assert.equal(asset.headers.get('cache-control'), 'public, max-age=3600');

    const ogImg = await fetch(`http://127.0.0.1:${vitrinePort}/images/og-share.png`);
    assert.equal(ogImg.status, 200);
    assert.equal(ogImg.headers.get('content-type'), 'image/png');

    const healthRes = await fetch(`http://127.0.0.1:${vitrinePort}/health`);
    assert.equal(healthRes.status, 200);
    const healthJson = await healthRes.json();
    assert.equal(healthJson.amazon?.partnerTag, undefined, 'partnerTag não deve ser exposta em /health');
    assert.equal(healthJson.amazon?.shareEnabled, true);
    assert.equal(healthJson.shopee?.enabled, true);
    assert.equal(healthJson.shopee?.shareEnabled, true);
    assert.equal(healthJson.shopee?.mode, 'sitestripe');
    assert.ok(Array.isArray(healthJson.shopee?.shortcuts) && healthJson.shopee.shortcuts.length >= 6);
    assert.equal(healthJson.shopee?.subId, undefined, 'subId Shopee não deve ser exposto em /health');
    assert.equal(healthJson.shopee?.affiliateId, undefined, 'affiliateId Shopee não deve ser exposto em /health');
    assert.equal(healthJson.freshnessHours, 24);
    assert.equal(healthJson.refreshPolicy?.onLoad, true);
    assert.equal(healthJson.refreshPolicy?.intervalMinutes, 30);

    const offersRes = await fetch(`http://127.0.0.1:${vitrinePort}/api/offers?sort=recent`, {
      headers: {'Accept-Encoding': 'gzip'},
    });
    assert.equal(offersRes.status, 200);
    const offersJson = await offersRes.json();
    assert.equal(offersJson.amazon?.partnerTag, undefined, 'partnerTag não deve ser exposta em /api/offers');
    assert.equal(offersJson.shopee?.affiliateId, undefined, 'affiliateId não deve ser exposto em /api/offers');
    assert.ok(Array.isArray(offersJson.shopee?.shortcuts) && offersJson.shopee.shortcuts.length >= 6);
    assert.equal(offersJson.offers.length, 2);
    assert.equal(offersJson.offers[0].id, 'off-2', 'mais recente (ATUALIZADO) aparece no topo');
    assert.equal(offersJson.offers[0].freshnessBadge, 'ATUALIZADO');
    assert.equal(offersJson.offers[1].freshnessBadge, 'NOVO');

    const couponFiltered = await fetch(`http://127.0.0.1:${vitrinePort}/api/offers?onlyWithCoupon=true&category=tecnologia`);
    assert.equal(couponFiltered.status, 200);
    const couponJson = await couponFiltered.json();
    assert.equal(couponJson.offers.length, 1);
    assert.equal(couponJson.offers[0].couponCode, 'ECHO15');

    const goRes = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/go?shortcut=deals`, {redirect: 'manual'});
    assert.equal(goRes.status, 302);
    assert.equal(goRes.headers.get('location'), 'https://www.amazon.com.br/gp/goldbox?tag=segredo-tag-20&linkCode=ll1&language=pt_BR');

    const shpGoDeals = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/go?shortcut=deals`, {redirect: 'manual'});
    assert.equal(shpGoDeals.status, 302);
    assert.equal(
      shpGoDeals.headers.get('location'),
      'https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fflash_sale&affiliate_id=99887766554&sub_id=subteste',
    );

    const shpGoCoupons = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/go?shortcut=coupons`, {redirect: 'manual'});
    assert.equal(shpGoCoupons.status, 302);
    assert.equal(
      shpGoCoupons.headers.get('location'),
      'https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fm%2Fcupons-diarios&affiliate_id=99887766554&sub_id=subteste',
    );

    const rootGzip = await fetch(`http://127.0.0.1:${vitrinePort}/`, {
      headers: {'Accept-Encoding': 'gzip'},
    });
    assert.equal(rootGzip.status, 200);
    assert.equal(rootGzip.headers.get('content-encoding'), 'gzip');

    // Conversor SiteStripe: URL Amazon vira link canonico com tag configurada no servidor (sem expor partnerTag separado)
    const convOk = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/sitestripe-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'https://www.amazon.com.br/dp/B09B8VGCR8/ref=sr_1_1?qid=123'}),
    });
    assert.equal(convOk.status, 200);
    const convJson = await convOk.json();
    assert.equal(convJson.ok, true);
    assert.equal(convJson.asin, 'B09B8VGCR8');
    assert.equal(convJson.partnerTag, undefined);
    assert.equal(convJson.url, 'https://www.amazon.com.br/dp/B09B8VGCR8?tag=segredo-tag-20&linkCode=ll1&language=pt_BR');

    // URL externa nao-Amazon -> 400
    const convBad = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/sitestripe-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'http://169.254.169.254/latest/meta-data'}),
    });
    assert.equal(convBad.status, 400);

    // Validação de link Shopee: URL comum não vira link afiliado (422) e SSRF -> 400
    const shpPlain = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/validate-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'https://shopee.com.br/product/1242044379/18699254225'}),
    });
    assert.equal(shpPlain.status, 422);
    const shpPlainJson = await shpPlain.json();
    assert.equal(shpPlainJson.isAffiliateLink, false);

    const shpSsrf = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/validate-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'http://127.0.0.1/admin'}),
    });
    assert.equal(shpSsrf.status, 400);

    // SiteStripe Shopee: URL de produto vira Universal Link oficial com affiliate_id do servidor e busca gera link afiliado
    const shpSiteStripeProduct = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/sitestripe-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'https://shopee.com.br/Creatina-i.1242044379.18699254225?sp_atk=noise'}),
    });
    assert.equal(shpSiteStripeProduct.status, 200);
    const shpSiteStripeJson = await shpSiteStripeProduct.json();
    assert.equal(shpSiteStripeJson.ok, true);
    assert.equal(shpSiteStripeJson.itemId, '18699254225');
    assert.equal(shpSiteStripeJson.affiliateId, undefined);
    assert.equal(
      shpSiteStripeJson.url,
      'https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fproduct%2F1242044379%2F18699254225&affiliate_id=99887766554&sub_id=subteste',
    );

    const shpSiteStripeBad = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/sitestripe-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'http://169.254.169.254/latest/meta-data'}),
    });
    assert.equal(shpSiteStripeBad.status, 400);

    // 1a coleta forçada -> 200 + encaminha X-Internal-Api-Key da api-busca e forcarAtualizacao=true
    const c1 = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect?force=1`, {method: 'POST'});
    assert.equal(c1.status, 200);
    assert.equal(receivedSearchKey, 'chave-teste-busca');
    assert.match(lastCollectUrl, /forcarAtualizacao=true/);
    const c1Json = await c1.json();
    assert.equal(c1Json.collection?.stores?.[0]?.retailer, 'AMAZON');
    assert.equal(c1Json.collection?.stores?.[0]?.status, 'SUCCESS');
    assert.equal(c1Json.collection?.stores?.[0]?.returned, 1);

    // Payload > 4096 bytes -> 413 Payload Too Large (2a requisicao na janela)
    const big = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({termo: 'x'.repeat(5000)}),
    });
    assert.equal(big.status, 413);

    // 3a requisicao no minuto (acima de COLLECT_RATE_MAX=2) -> 429 + Retry-After
    const limited = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect`, {method: 'POST'});
    assert.equal(limited.status, 429);
    assert.equal(limited.headers.get('retry-after'), '60');
  } finally {
    proc.kill();
    mockApi.close();
  }
});

test('POST /api/collect?termo normaliza variacoes e isola cooldown por termo', async () => {
  const collectCalls = [];
  const mockApi = http.createServer((req, res) => {
    if (req.url.startsWith('/ofertas/coletar-e-filtrar')) {
      collectCalls.push(req.url);
      res.writeHead(200, {'Content-Type': 'application/json'});
      return res.end(JSON.stringify({totalReturned: 1, storeStatuses: [], filterDispatch: {status: 'SENT', approvedCount: 1, rejectedCount: 0}}));
    }
    res.writeHead(200, {'Content-Type': 'application/json'});
    res.end(JSON.stringify({content: []}));
  });

  const apiPort = await listenEphemeral(mockApi);
  const vitrinePort = apiPort + 1001;
  const proc = spawn(process.execPath, ['server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      PORT: String(vitrinePort),
      API_URL: `http://127.0.0.1:${apiPort}/api/v1/filter/offers`,
      SEARCH_API_URL: `http://127.0.0.1:${apiPort}/ofertas/coletar-e-filtrar`,
      COLLECT_COOLDOWN_MS: '60000',
      COLLECT_RATE_MAX: '10',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('timeout starting server.mjs')), 5000);
      proc.stdout.on('data', chunk => {
        if (String(chunk).includes('Achô:')) {
          clearTimeout(timer);
          resolve();
        }
      });
      proc.on('exit', code => {
        clearTimeout(timer);
        reject(new Error('server.mjs saiu com codigo ' + code));
      });
    });

    const r1 = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect?force=1`, {method: 'POST'});
    assert.equal(r1.status, 200);
    const r2 = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect?termo=airfyers&force=1`, {method: 'POST'});
    assert.equal(r2.status, 200);
    const r2Json = await r2.json();
    assert.equal(r2Json.searchTerm, 'air fryer');
    assert.equal(r2Json.cooldown, undefined);

    const r3 = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect?termo=mousepad&force=1`, {method: 'POST'});
    assert.equal(r3.status, 200);
    const r3Json = await r3.json();
    assert.equal(r3Json.searchTerm, 'mousepad');
    assert.equal(r3Json.searchPage, 1);

    const r4 = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect?termo=mousepad&force=1&pagina=2&limite=80`, {method: 'POST'});
    assert.equal(r4.status, 200);
    const r4Json = await r4.json();
    assert.equal(r4Json.searchTerm, 'mousepad');
    assert.equal(r4Json.searchPage, 2);
    assert.equal(r4Json.cooldown, undefined);

    assert.equal(collectCalls.length, 4);
    assert.match(collectCalls[1], /termo=air\+fryer|termo=air%20fryer/);
    assert.match(collectCalls[2], /termo=mousepad/);
    assert.match(collectCalls[3], /termo=mousepad/);
    assert.match(collectCalls[3], /pagina=2/);
    assert.match(collectCalls[3], /limite=80/);
    assert.match(collectCalls[3], /forcarAtualizacao=true/);

    // /api/img-proxy bloqueia HTTP, hosts externos nao-Shopee e SSRF
    for (const badUrl of [
      'http://down-br.img.susercontent.com/file/abc',
      'https://evil.example.com/img.jpg',
      'https://169.254.169.254/latest',
      'https://127.0.0.1/img.jpg',
    ]) {
      const proxyRes = await fetch(`http://127.0.0.1:${vitrinePort}/api/img-proxy?url=${encodeURIComponent(badUrl)}`);
      assert.equal(proxyRes.status, 400, `URL bloqueada deve retornar 400: ${badUrl}`);
    }

    // /api/shopee/import sem SHOPEE_IMPORT_TOKEN configurada retorna 404
    const importDisabled = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify([{title: 'Teste'}]),
    });
    assert.equal(importDisabled.status, 404);
  } finally {
    proc.kill();
    mockApi.close();
  }
});

test('POST /api/shopee/import exige X-Import-Token (401) e repassa lote > 4KB com SEARCH_API_KEY', async () => {
  let receivedImportKey = null;
  let receivedBatchSize = 0;
  const mockApi = http.createServer((req, res) => {
    if (req.method === 'POST' && req.url === '/ofertas/shopee/manual/lote') {
      receivedImportKey = req.headers['x-internal-api-key'] || null;
      const chunks = [];
      req.on('data', c => chunks.push(c));
      req.on('end', () => {
        const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        receivedBatchSize = Array.isArray(parsed) ? parsed.length : 0;
        res.writeHead(200, {'Content-Type': 'application/json'});
        res.end(JSON.stringify({
          accepted: receivedBatchSize,
          rejected: 0,
          filterDispatch: {status: 'SENT', approvedCount: receivedBatchSize, rejectedCount: 0},
        }));
      });
      return;
    }
    res.writeHead(200, {'Content-Type': 'application/json'});
    res.end(JSON.stringify({content: []}));
  });

  const apiPort = await listenEphemeral(mockApi);
  const vitrinePort = apiPort + 1002;
  const proc = spawn(process.execPath, ['server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      PORT: String(vitrinePort),
      SEARCH_SERVICE_URL: `http://127.0.0.1:${apiPort}`,
      SEARCH_API_KEY: 'chave-busca-import',
      SHOPEE_IMPORT_TOKEN: 'segredo-import-1212',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('timeout starting server.mjs')), 5000);
      proc.stdout.on('data', chunk => {
        if (String(chunk).includes('Achô:')) {
          clearTimeout(timer);
          resolve();
        }
      });
      proc.on('exit', code => {
        clearTimeout(timer);
        reject(new Error('server.mjs saiu com codigo ' + code));
      });
    });

    const payload = Array.from({length: 25}, (_, i) => ({
      productUrl: `https://shopee.com.br/product/123/${1000 + i}`,
      title: `Oferta Shopee ${i} ` + 'x'.repeat(200),
      currentPrice: 49.9,
      originalPrice: 99.9,
      imageUrl: 'https://down-br.img.susercontent.com/file/br-11134207-7r98o-test',
      inStock: true,
    }));
    const rawBody = JSON.stringify(payload);
    assert.ok(rawBody.length > 4096, 'payload de teste deve exceder 4096 bytes');

    const noToken = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: rawBody,
    });
    assert.equal(noToken.status, 401);

    const badToken = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Import-Token': 'errado'},
      body: rawBody,
    });
    assert.equal(badToken.status, 401);

    const okRes = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Import-Token': 'segredo-import-1212'},
      body: rawBody,
    });
    assert.equal(okRes.status, 200);
    const okJson = await okRes.json();
    assert.equal(okJson.accepted, 25);
    assert.equal(okJson.rejected, 0);
    assert.equal(okJson.filterDispatch?.status, 'SENT');
    assert.equal(receivedImportKey, 'chave-busca-import');
    assert.equal(receivedBatchSize, 25);
    const okText = JSON.stringify(okJson);
    assert.equal(okText.includes('chave-busca-import'), false);
    assert.equal(okText.includes('segredo-import-1212'), false);
    assert.equal(okText.includes(`127.0.0.1:${apiPort}`), false);

    const tooMany = await fetch(`http://127.0.0.1:${vitrinePort}/api/shopee/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Import-Token': 'segredo-import-1212'},
      body: JSON.stringify(Array.from({length: 101}, (_, i) => ({id: i}))),
    });
    assert.equal(tooMany.status, 400);
  } finally {
    proc.kill();
    mockApi.close();
  }
});

test('POST /api/amazon/import exige X-Import-Token (401), valida ASIN, reconstroi tag e repassa para /ofertas/amazon/sitestripe', async () => {
  const receivedItems = [];
  const receivedKeys = [];
  const mockApi = http.createServer((req, res) => {
    if (req.method === 'POST' && req.url === '/ofertas/amazon/sitestripe') {
      receivedKeys.push(req.headers['x-internal-api-key'] || null);
      const chunks = [];
      req.on('data', c => chunks.push(c));
      req.on('end', () => {
        const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        receivedItems.push(parsed);
        res.writeHead(200, {'Content-Type': 'application/json'});
        res.end(JSON.stringify({
          filterDispatch: {status: 'SENT', approvedCount: 1, rejectedCount: 0},
        }));
      });
      return;
    }
    res.writeHead(200, {'Content-Type': 'application/json'});
    res.end(JSON.stringify({content: []}));
  });

  const apiPort = await listenEphemeral(mockApi);
  const vitrinePort = apiPort + 1003;
  const proc = spawn(process.execPath, ['server.mjs'], {
    cwd: new URL('..', import.meta.url),
    env: {
      ...process.env,
      PORT: String(vitrinePort),
      SEARCH_SERVICE_URL: `http://127.0.0.1:${apiPort}`,
      SEARCH_API_KEY: 'chave-busca-amazon',
      SHOPEE_IMPORT_TOKEN: 'segredo-import-1212',
      RETAILER_AMAZON_PARTNER_TAG: 'tag-servidor-20',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('timeout starting server.mjs')), 5000);
      proc.stdout.on('data', chunk => {
        if (String(chunk).includes('Achô:')) {
          clearTimeout(timer);
          resolve();
        }
      });
      proc.on('exit', code => {
        clearTimeout(timer);
        reject(new Error('server.mjs saiu com codigo ' + code));
      });
    });

    const validItems = Array.from({length: 15}, (_, i) => ({
      asin: `B09B8XVS${String(i).padStart(2, '0')}`,
      title: `Echo Dot Oferta ${i} ` + 'x'.repeat(200),
      currentPrice: 299.9,
      originalPrice: 499.9,
      imageUrl: 'https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg',
      productUrl: `https://www.amazon.com.br/dp/B09B8XVS${String(i).padStart(2, '0')}`,
      urlAffiliate: 'https://www.amazon.com.br/dp/FAKE?tag=tag-errada-20',
      discountPct: 40,
      primeExclusive: i % 2 === 0,
      campaignTag: i === 0 ? '12.12' : null,
      inStock: true,
    }));
    const payload = [
      ...validItems,
      {
        asin: 'invalid-asin',
        title: 'ASIN inválido',
        currentPrice: 100,
        originalPrice: 150,
        imageUrl: 'https://m.media-amazon.com/images/I/x.jpg',
        inStock: true,
      },
      {
        asin: 'B09B8XVZZZ',
        title: 'Sem estoque',
        currentPrice: 100,
        originalPrice: 150,
        imageUrl: 'https://m.media-amazon.com/images/I/x.jpg',
        inStock: false,
      },
    ];
    const rawBody = JSON.stringify(payload);
    assert.ok(rawBody.length > 4096, 'payload de teste deve exceder 4096 bytes');

    const noToken = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: rawBody,
    });
    assert.equal(noToken.status, 401);

    const okRes = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/import`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json', 'X-Import-Token': 'segredo-import-1212'},
      body: rawBody,
    });
    assert.equal(okRes.status, 200);
    const okJson = await okRes.json();
    assert.equal(okJson.accepted, 15);
    assert.equal(okJson.rejected, 2);
    assert.equal(okJson.filterDispatch?.status, 'SENT');
    assert.equal(okJson.filterDispatch?.approvedCount, 15);
    assert.equal(receivedItems.length, 15);
    assert.ok(receivedKeys.every(k => k === 'chave-busca-amazon'));

    const first = receivedItems.find(x => x.productUrlOrAsin === 'B09B8XVS00');
    const second = receivedItems.find(x => x.productUrlOrAsin === 'B09B8XVS01');
    assert.equal(first.affiliateUrl, 'https://www.amazon.com.br/dp/B09B8XVS00?tag=tag-servidor-20');
    assert.equal(first.campaignTag, '12.12');
    assert.equal(second.campaignTag, undefined);

    const okText = JSON.stringify(okJson);
    assert.equal(okText.includes('chave-busca-amazon'), false);
    assert.equal(okText.includes('segredo-import-1212'), false);
    assert.equal(okText.includes(`127.0.0.1:${apiPort}`), false);
  } finally {
    proc.kill();
    mockApi.close();
  }
});
