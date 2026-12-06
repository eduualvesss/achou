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
  const mockApi = http.createServer((req, res) => {
    if (req.url.startsWith('/ofertas/coletar-e-filtrar')) {
      receivedSearchKey = req.headers['x-internal-api-key'] || null;
      lastCollectUrl = req.url;
      res.writeHead(200, {'Content-Type': 'application/json'});
      return res.end(JSON.stringify({totalReturned: 1, storeStatuses: [{status: 'SUCCESS'}], filterDispatch: {status: 'SENT', approvedCount: 1, rejectedCount: 0}}));
    }
    res.writeHead(200, {'Content-Type': 'application/json'});
    res.end(JSON.stringify({content: []}));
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

    const asset = await fetch(`http://127.0.0.1:${vitrinePort}/images/logo.svg`);
    assert.equal(asset.status, 200);
    assert.equal(asset.headers.get('cache-control'), 'public, max-age=3600');

    const ogImg = await fetch(`http://127.0.0.1:${vitrinePort}/images/og-share.png`);
    assert.equal(ogImg.status, 200);
    assert.equal(ogImg.headers.get('content-type'), 'image/png');

    const healthRes = await fetch(`http://127.0.0.1:${vitrinePort}/health`);
    assert.equal(healthRes.status, 200);
    const healthJson = await healthRes.json();
    assert.equal(healthJson.amazon?.partnerTag, 'achoupromo0f-20');
    assert.equal(healthJson.amazon?.shareEnabled, true);
    assert.equal(healthJson.refreshPolicy?.onLoad, true);
    assert.equal(healthJson.refreshPolicy?.intervalMinutes, 30);

    const offersRes = await fetch(`http://127.0.0.1:${vitrinePort}/api/offers`, {
      headers: {'Accept-Encoding': 'gzip'},
    });
    assert.equal(offersRes.status, 200);
    const offersJson = await offersRes.json();
    assert.equal(offersJson.amazon?.partnerTag, 'achoupromo0f-20');

    const rootGzip = await fetch(`http://127.0.0.1:${vitrinePort}/`, {
      headers: {'Accept-Encoding': 'gzip'},
    });
    assert.equal(rootGzip.status, 200);
    assert.equal(rootGzip.headers.get('content-encoding'), 'gzip');

    // Conversor SiteStripe: URL Amazon vira link canonico com tag achoupromo0f-20&linkCode=ll1&language=pt_BR
    const convOk = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/sitestripe-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'https://www.amazon.com.br/dp/B09B8VGCR8/ref=sr_1_1?qid=123'}),
    });
    assert.equal(convOk.status, 200);
    const convJson = await convOk.json();
    assert.equal(convJson.ok, true);
    assert.equal(convJson.asin, 'B09B8VGCR8');
    assert.equal(convJson.url, 'https://www.amazon.com.br/dp/B09B8VGCR8?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR');

    // URL externa nao-Amazon -> 400
    const convBad = await fetch(`http://127.0.0.1:${vitrinePort}/api/amazon/sitestripe-link`, {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({input: 'http://169.254.169.254/latest/meta-data'}),
    });
    assert.equal(convBad.status, 400);

    // 1a coleta forçada -> 200 + encaminha X-Internal-Api-Key da api-busca e forcarAtualizacao=true
    const c1 = await fetch(`http://127.0.0.1:${vitrinePort}/api/collect?force=1`, {method: 'POST'});
    assert.equal(c1.status, 200);
    assert.equal(receivedSearchKey, 'chave-teste-busca');
    assert.match(lastCollectUrl, /forcarAtualizacao=true/);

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
