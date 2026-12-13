/**
 * Importador de ofertas Shopee (Flash Sale / Ofertas do Dia / Cupons) para api-busca.
 *
 * Uso:
 *   SEARCH_SERVICE_URL=http://localhost:8080 FILTER_INTERNAL_API_KEY=... node scripts/shopee-import.mjs ofertas-shopee.json
 *   node scripts/shopee-import.mjs ofertas-shopee.json --dry-run
 *
 * Snippet para rodar no Console do Chrome logado em shopee.com.br (flash_sale ou m/cupons-diarios):
 * (() => {
 *   const parseBRL = t => { const m = String(t || '').match(/[\d.]+,\d{2}/); return m ? Number(m[0].replace(/\./g, '').replace(',', '.')) : null; };
 *   const normImg = s => !s ? null : (/^[a-z0-9_-]{20,}$/i.test(s) ? 'https://down-br.img.susercontent.com/file/' + s.replace(/_tn$/, '') : s.replace(/^\/\//, 'https://').replace(/^http:\/\//i, 'https://'));
 *   const cards = [...document.querySelectorAll('a[href*="-i."], a[href*="/product/"]')];
 *   const seen = new Set(), out = [];
 *   for (const a of cards) {
 *     const url = new URL(a.href, location.origin).href.split('?')[0];
 *     const m = url.match(/(?:-i\.|\/product\/)(\d+)[./](\d+)/);
 *     if (!m || seen.has(m[2])) continue;
 *     seen.add(m[2]);
 *     const box = a.closest('div, li') || a;
 *     const title = (box.querySelector('[data-sqe="name"], img')?.alt || a.innerText || '').trim().split('\n')[0].slice(0, 220);
 *     const prices = [...box.innerText.matchAll(/R\$\s*[\d.]+,\d{2}/g)].map(x => parseBRL(x[0])).filter(Boolean);
 *     const currentPrice = prices.length ? Math.min(...prices) : null;
 *     const originalPrice = prices.length > 1 ? Math.max(...prices) : null;
 *     const imgEl = box.querySelector('img');
 *     const imageUrl = normImg(imgEl?.currentSrc || imgEl?.src || imgEl?.dataset?.src);
 *     if (!title || !currentPrice || !originalPrice || originalPrice <= currentPrice || !imageUrl) continue;
 *     out.push({ productUrl: `https://shopee.com.br/product/${m[1]}/${m[2]}`, externalId: m[2], sellerId: m[1], title, currentPrice, originalPrice, imageUrl, inStock: true, officialStore: /mall|oficial/i.test(box.innerText) });
 *   }
 *   copy(JSON.stringify(out, null, 2)); console.log('Copiado para clipboard:', out.length);
 * })();
 */
import {readFile} from 'node:fs/promises';

const SHOPEE_IMG_HASH_RE = /^(?:[a-z]{2}-\d+-[a-z0-9_-]+|[0-9a-f]{32})(?:_tn)?$/i;
const SHOPEE_CDN_PREFIX = 'https://down-br.img.susercontent.com/file/';

function normalizeImage(raw) {
  if (typeof raw !== 'string' || !raw.trim()) return null;
  const s = raw.trim();
  const stripTn = v => (v.endsWith('_tn') ? v.slice(0, -3) : v);
  if (SHOPEE_IMG_HASH_RE.test(s)) return SHOPEE_CDN_PREFIX + stripTn(s);
  if (s.startsWith('/file/') || s.startsWith('file/')) {
    const rest = s.startsWith('/') ? s.slice(6) : s.slice(5);
    return rest && !rest.includes('..') ? SHOPEE_CDN_PREFIX + stripTn(rest) : null;
  }
  const url = s.startsWith('//') ? 'https:' + s : s.replace(/^http:\/\//i, 'https://');
  try {
    const u = new URL(url);
    if (u.protocol !== 'https:' || u.username || u.password) return null;
    if ((u.hostname === 'cf.shopee.com.br' || u.hostname === 'cf.shopee.sg') && u.pathname.startsWith('/file/')) {
      return SHOPEE_CDN_PREFIX + stripTn(u.pathname.slice(6));
    }
    return u.href;
  } catch {
    return null;
  }
}

function isValidQualityOffer(item) {
  const imageUrl = normalizeImage(item?.imageUrl);
  const current = Number(item?.currentPrice);
  const original = Number(item?.originalPrice);
  if (!item?.productUrl || !item?.title || !imageUrl || item?.inStock !== true) return false;
  if (!Number.isFinite(current) || current <= 0 || !Number.isFinite(original) || original <= current) return false;
  const pct = ((original - current) / original) * 100;
  return pct >= 10 && pct <= 90;
}

const args = process.argv.slice(2);
const filePath = args.find(a => !a.startsWith('--'));
if (!filePath) {
  console.error('Uso: node scripts/shopee-import.mjs <arquivo.json> [--campaign=<tag>] [--dry-run]');
  process.exit(1);
}
const campaignFlag = args.find(a => a.startsWith('--campaign='));
const campaignTag = campaignFlag ? campaignFlag.split('=')[1] : null;
const dryRun = args.includes('--dry-run');

const rawList = JSON.parse(await readFile(filePath, 'utf8'));
if (!Array.isArray(rawList)) {
  console.error('O arquivo JSON deve conter um array de ofertas.');
  process.exit(1);
}

const validItems = [];
for (const raw of rawList) {
  const resolvedCampaignTag = raw?.campaignTag || campaignTag;
  const normalized = {
    ...raw,
    imageUrl: normalizeImage(raw?.imageUrl),
    inStock: raw?.inStock ?? true,
    ...(resolvedCampaignTag ? {campaignTag: resolvedCampaignTag} : {}),
  };
  if (isValidQualityOffer(normalized)) validItems.push(normalized);
}

console.log(`Shopee import: ${rawList.length} lidos, ${validItems.length} aprovados na pré-validação (${rawList.length - validItems.length} descartados).`);
if (dryRun || !validItems.length) process.exit(0);

const importTargetUrl = (process.env.IMPORT_TARGET_URL || '').trim();
const importToken = (process.env.IMPORT_TOKEN || '').trim();
if (importTargetUrl && !importToken) {
  console.error('Defina IMPORT_TOKEN quando IMPORT_TARGET_URL estiver configurada.');
  process.exit(1);
}
const useImportProxy = Boolean(importTargetUrl && importToken);

const baseUrl = (process.env.SEARCH_SERVICE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const apiKey = process.env.FILTER_INTERNAL_API_KEY || process.env.SEARCH_INTERNAL_API_KEY || '';
const endpoint = useImportProxy ? importTargetUrl : `${baseUrl}/ofertas/shopee/manual/lote`;

for (let i = 0; i < validItems.length; i += 100) {
  const chunk = validItems.slice(i, i + 100);
  const headers = {'Content-Type': 'application/json', Accept: 'application/json'};
  if (useImportProxy) {
    headers['X-Import-Token'] = importToken;
  } else if (apiKey) {
    headers['X-Internal-Api-Key'] = apiKey;
  }
  const res = await fetch(endpoint, {method: 'POST', headers, body: JSON.stringify(chunk)});
  const body = await res.json().catch(() => ({}));
  if (!res.ok) {
    console.error(`Falha no lote ${i / 100 + 1}: HTTP ${res.status}`, body);
    process.exit(1);
  }
  console.log(`Lote ${i / 100 + 1}: aceitos=${body.accepted} rejeitados=${body.rejected} filterStatus=${body.filterDispatch?.status}`);
}
