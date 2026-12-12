/**
 * Importador de ofertas Amazon Brasil (SiteStripe / Console do Chrome) para POST /api/amazon/import.
 *
 * Uso:
 *   IMPORT_TARGET_URL=https://acho-ofertas.vercel.app/api/amazon/import IMPORT_TOKEN=... node scripts/amazon-import.mjs ofertas-amazon.json
 *   node scripts/amazon-import.mjs ofertas-amazon.json --dry-run
 */
import {readFile} from 'node:fs/promises';

const AMAZON_ASIN_RE = /^[A-Z0-9]{10}$/;

function normalizeHttpsImage(raw) {
  if (typeof raw !== 'string' || !raw.trim()) return null;
  const s = raw.trim();
  const url = s.startsWith('//') ? 'https:' + s : s.replace(/^http:\/\//i, 'https://');
  try {
    const u = new URL(url);
    if (u.protocol !== 'https:' || u.username || u.password || u.href.length > 500) return null;
    return u.href;
  } catch {
    return null;
  }
}

function isValidAmazonOffer(item) {
  const asin = typeof item?.asin === 'string' ? item.asin.trim() : '';
  const title = typeof item?.title === 'string' ? item.title.trim() : '';
  const imageUrl = normalizeHttpsImage(item?.imageUrl);
  const current = Number(item?.currentPrice);
  const original = Number(item?.originalPrice);
  if (!AMAZON_ASIN_RE.test(asin) || !title || !imageUrl || item?.inStock === false) return false;
  if (!Number.isFinite(current) || current <= 0 || !Number.isFinite(original) || original <= current) return false;
  const pct = ((original - current) / original) * 100;
  return pct >= 10 && pct <= 90;
}

const args = process.argv.slice(2);
const filePath = args.find(a => !a.startsWith('--'));
if (!filePath) {
  console.error('Uso: node scripts/amazon-import.mjs <arquivo.json> [--dry-run]');
  process.exit(1);
}
const dryRun = args.includes('--dry-run');

const rawList = JSON.parse(await readFile(filePath, 'utf8'));
if (!Array.isArray(rawList)) {
  console.error('O arquivo JSON deve conter um array de ofertas.');
  process.exit(1);
}

const validItems = [];
for (const raw of rawList) {
  const normalized = {
    ...raw,
    asin: typeof raw?.asin === 'string' ? raw.asin.trim() : '',
    imageUrl: normalizeHttpsImage(raw?.imageUrl),
    inStock: raw?.inStock ?? true,
    campaignTag: typeof raw?.campaignTag === 'string' && raw.campaignTag.trim() ? raw.campaignTag.trim() : null,
  };
  if (isValidAmazonOffer(normalized)) validItems.push(normalized);
}

console.log(`Amazon import: ${rawList.length} lidos, ${validItems.length} aprovados na pré-validação (${rawList.length - validItems.length} descartados).`);
if (dryRun || !validItems.length) process.exit(0);

const importTargetUrl = (process.env.IMPORT_TARGET_URL || '').trim();
const importToken = (process.env.IMPORT_TOKEN || '').trim();
if (!importTargetUrl || !importToken) {
  console.error('Defina IMPORT_TARGET_URL e IMPORT_TOKEN para enviar o lote.');
  process.exit(1);
}

for (let i = 0; i < validItems.length; i += 100) {
  const chunk = validItems.slice(i, i + 100);
  const res = await fetch(importTargetUrl, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      'X-Import-Token': importToken,
    },
    body: JSON.stringify(chunk),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) {
    console.error(`Falha no lote ${i / 100 + 1}: HTTP ${res.status}`, body);
    process.exit(1);
  }
  console.log(`Lote ${i / 100 + 1}: aceitos=${body.accepted} rejeitados=${body.rejected} filterStatus=${body.filterDispatch?.status}`);
}
