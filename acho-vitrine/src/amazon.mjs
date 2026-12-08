import {extractAmazonAsin, safeLink} from '../public/domain.js';

export const DEFAULT_AMAZON_TAG = 'achoupromo0f-20';

export function sanitizeAmazonTag(tag = DEFAULT_AMAZON_TAG) {
  const t = String(tag || '').trim();
  return /^[a-zA-Z0-9_-]{3,40}$/.test(t) ? t : DEFAULT_AMAZON_TAG;
}

export function resolveServerAmazonTag(env = process.env) {
  const rawTag = (env.AMAZON_ASSOCIATE_TAG || env.RETAILER_AMAZON_PARTNER_TAG || DEFAULT_AMAZON_TAG).trim();
  return sanitizeAmazonTag(rawTag);
}

function siteStripeQuery(tag = DEFAULT_AMAZON_TAG) {
  return `tag=${encodeURIComponent(sanitizeAmazonTag(tag))}&linkCode=ll1&language=pt_BR`;
}

export function buildAmazonSiteStripeUrl(input = '', tag = DEFAULT_AMAZON_TAG) {
  const safeTag = sanitizeAmazonTag(tag);
  const qs = siteStripeQuery(safeTag);
  const raw = String(input || '').trim();
  if (!raw) return `https://www.amazon.com.br/gp/goldbox?${qs}`;
  if (/^https?:\/\//i.test(raw)) {
    const safe = safeLink(raw);
    if (safe) {
      const u = new URL(safe);
      const host = u.hostname.toLowerCase();
      if (host === 'amzn.to') return u.href;
      if (host === 'amazon.com.br' || host === 'www.amazon.com.br') {
        const asin = extractAmazonAsin(u.pathname);
        if (asin) return `https://www.amazon.com.br/dp/${asin}?${qs}`;
        u.searchParams.set('tag', safeTag);
        u.searchParams.set('linkCode', 'll1');
        u.searchParams.set('language', 'pt_BR');
        return u.href;
      }
      if (host === 'a.co') return u.href;
    }
  }
  const asin = extractAmazonAsin(raw);
  if (asin) return `https://www.amazon.com.br/dp/${asin}?${qs}`;
  return `https://www.amazon.com.br/s?k=${encodeURIComponent(raw)}&${qs}`;
}

export function amazonSiteStripeShortcuts(tag = DEFAULT_AMAZON_TAG) {
  const t = sanitizeAmazonTag(tag);
  const qs = siteStripeQuery(t);
  return [
    {id: 'deals', label: 'Ofertas do Dia', path: '/api/amazon/go?shortcut=deals', url: `https://www.amazon.com.br/gp/goldbox?${qs}`},
    {id: 'bestsellers', label: 'Mais Vendidos', path: '/api/amazon/go?shortcut=bestsellers', url: `https://www.amazon.com.br/gp/bestsellers?${qs}`},
    {id: 'celulares', label: 'Celulares', path: '/api/amazon/go?q=smartphone', url: buildAmazonSiteStripeUrl('smartphone', t)},
    {id: 'informatica', label: 'Informática', path: '/api/amazon/go?q=notebook+ssd+monitor', url: buildAmazonSiteStripeUrl('notebook ssd monitor', t)},
    {id: 'casa', label: 'Casa & Cozinha', path: '/api/amazon/go?q=air+fryer+cafeteira', url: buildAmazonSiteStripeUrl('air fryer cafeteira', t)},
    {id: 'games', label: 'Games', path: '/api/amazon/go?q=playstation+nintendo+xbox', url: buildAmazonSiteStripeUrl('playstation nintendo xbox', t)},
  ];
}

export function buildAmazonSearchShareData(query = '', tag = DEFAULT_AMAZON_TAG) {
  const url = buildAmazonSiteStripeUrl(query, tag);
  const q = String(query || '').trim();
  const title = q ? `Busca Amazon: ${q} · Achô` : 'Ofertas do Dia na Amazon · Achô';
  const text = q
    ? `Achô na Amazon: confira "${q}" com nosso link de associado`
    : 'Achô na Amazon: confira as Ofertas do Dia na Amazon Brasil';
  return {title, text, url, whatsappUrl: `https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}
