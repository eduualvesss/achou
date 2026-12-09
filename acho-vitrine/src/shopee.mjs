import {safeLink} from '../public/domain.js';

export const ALLOWED_SHOPEE_AFFILIATE_HOSTS = new Set(['s.shopee.com.br', 'shope.ee', 'shp.ee']);
export const ALLOWED_SHOPEE_WEB_HOSTS = new Set(['shopee.com.br', 'www.shopee.com.br']);
export const ALLOWED_SHOPEE_REDIRECT_HOSTS = new Set([
  's.shopee.com.br',
  'shope.ee',
  'shp.ee',
  'shopee.com.br',
  'www.shopee.com.br',
]);
export const SHOPEE_AFFILIATE_PORTAL_URL = 'https://affiliate.shopee.com.br/offer/custom_link';

const SHORT_LINK_PATH_RE = /^\/[A-Za-z0-9_-]{4,64}\/?$/;
const PRODUCT_PATH_IDS_RE = /\/product\/(\d+)\/(\d+)/;
const SLUG_PATH_IDS_RE = /-i\.(\d+)\.(\d+)/;

function isPrivateIpv4(host) {
  const m = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
  if (!m) return false;
  const octets = m.slice(1).map(Number);
  if (octets.some(n => n > 255)) return true;
  const [a, b] = octets;
  return (
    a === 0 ||
    a === 10 ||
    a === 127 ||
    (a === 169 && b === 254) ||
    (a === 172 && b >= 16 && b <= 31) ||
    (a === 192 && b === 168) ||
    (a === 100 && b >= 64 && b <= 127) ||
    a >= 224
  );
}

export function isBlockedSsrfHost(rawHost) {
  if (typeof rawHost !== 'string' || !rawHost.trim()) return true;
  let host = rawHost.trim().toLowerCase();
  if (host.startsWith('[') && host.endsWith(']')) host = host.slice(1, -1);
  host = host.replace(/\.+$/, '');
  if (!host) return true;
  if (
    host === 'localhost' ||
    host === 'metadata' ||
    host === 'metadata.google.internal' ||
    host.endsWith('.localhost') ||
    host.endsWith('.local') ||
    host.endsWith('.internal') ||
    host.endsWith('.localdomain')
  ) {
    return true;
  }
  if (isPrivateIpv4(host)) return true;
  if (/^(0x[0-9a-f]+|\d+)$/i.test(host)) return true;
  if (host.includes(':')) {
    if (
      host === '::' ||
      host === '::1' ||
      host.startsWith('fe80:') ||
      host.startsWith('fc') ||
      host.startsWith('fd') ||
      host.startsWith('ff') ||
      host.startsWith('::ffff:')
    ) {
      return true;
    }
  }
  return false;
}

export function isShopeeAffiliateShortUrl(rawUrl) {
  const safe = safeLink(String(rawUrl || '').trim());
  if (!safe) return false;
  let u;
  try {
    u = new URL(safe);
  } catch {
    return false;
  }
  const host = u.hostname.toLowerCase();
  if (isBlockedSsrfHost(host) || !ALLOWED_SHOPEE_AFFILIATE_HOSTS.has(host)) {
    return false;
  }
  if (!SHORT_LINK_PATH_RE.test(u.pathname)) {
    return false;
  }
  return !u.search.toLowerCase().includes('utm_source=shopee_affiliate');
}

export function extractShopeeIds(rawUrl) {
  const raw = String(rawUrl || '').trim();
  if (!raw) return {shopId: null, itemId: null};
  const m1 = raw.match(PRODUCT_PATH_IDS_RE);
  if (m1) return {shopId: m1[1], itemId: m1[2]};
  const m2 = raw.match(SLUG_PATH_IDS_RE);
  if (m2) return {shopId: m2[1], itemId: m2[2]};
  return {shopId: null, itemId: null};
}

function buildCanonicalProductUrl(shopId, itemId) {
  return shopId && itemId ? `https://shopee.com.br/product/${shopId}/${itemId}` : null;
}

async function expandShopeeShortUrlDetailed(shortUrl, fetchImpl = fetch) {
  if (!isShopeeAffiliateShortUrl(shortUrl)) {
    return {status: 'blocked', reason: 'invalid_initial_shortlink'};
  }
  let current = new URL(shortUrl.trim()).href;
  for (let hop = 0; hop < 5; hop++) {
    let u;
    try {
      u = new URL(current);
    } catch {
      return {status: 'blocked', reason: 'malformed_hop_url'};
    }
    const host = u.hostname.toLowerCase();
    if (u.protocol !== 'https:' || u.username || u.password || isBlockedSsrfHost(host)) {
      return {status: 'blocked', reason: 'ssrf_or_insecure_hop'};
    }
    if (!ALLOWED_SHOPEE_REDIRECT_HOSTS.has(host)) {
      return {status: 'blocked', reason: 'disallowed_redirect_host'};
    }
    if (ALLOWED_SHOPEE_WEB_HOSTS.has(host)) {
      const {shopId, itemId} = extractShopeeIds(current);
      return {
        status: 'ok',
        expandedUrl: current,
        canonicalProductUrl: buildCanonicalProductUrl(shopId, itemId),
        shopId,
        itemId,
      };
    }

    let res;
    try {
      res = await fetchImpl(current, {method: 'HEAD', redirect: 'manual', signal: AbortSignal.timeout(4000)});
      if (res.status === 405) {
        res = await fetchImpl(current, {method: 'GET', redirect: 'manual', signal: AbortSignal.timeout(4000)});
      }
    } catch {
      return {status: 'unavailable'};
    }

    const location = res.headers?.get?.('location');
    if (!location) {
      return {status: 'unavailable'};
    }

    let nextUrl;
    try {
      nextUrl = new URL(location, current);
    } catch {
      return {status: 'blocked', reason: 'malformed_redirect_location'};
    }
    const nextHost = nextUrl.hostname.toLowerCase();
    if (nextUrl.protocol !== 'https:' || nextUrl.username || nextUrl.password || isBlockedSsrfHost(nextHost)) {
      return {status: 'blocked', reason: 'ssrf_or_insecure_redirect'};
    }
    if (!ALLOWED_SHOPEE_REDIRECT_HOSTS.has(nextHost)) {
      return {status: 'blocked', reason: 'disallowed_redirect_host'};
    }
    current = nextUrl.href;
    if (ALLOWED_SHOPEE_WEB_HOSTS.has(nextHost)) {
      const {shopId, itemId} = extractShopeeIds(current);
      return {
        status: 'ok',
        expandedUrl: current,
        canonicalProductUrl: buildCanonicalProductUrl(shopId, itemId),
        shopId,
        itemId,
      };
    }
  }
  return {status: 'unavailable'};
}

export async function expandShopeeShortUrl(shortUrl, fetchImpl = fetch) {
  const result = await expandShopeeShortUrlDetailed(shortUrl, fetchImpl);
  if (result.status !== 'ok') return null;
  return {
    expandedUrl: result.expandedUrl,
    canonicalProductUrl: result.canonicalProductUrl,
    shopId: result.shopId,
    itemId: result.itemId,
  };
}

export async function validateShopeeLink(rawInput, {fetchImpl = fetch, expand = true} = {}) {
  const input = String(rawInput || '').trim();
  if (!input || !/^https?:\/\//i.test(input)) {
    return {
      status: 400,
      body: {ok: false, error: 'Cole um link oficial HTTPS de afiliado da Shopee Brasil (s.shopee.com.br).'},
    };
  }
  if (/^http:\/\//i.test(input)) {
    return {
      status: 400,
      body: {ok: false, error: 'Somente links HTTPS da Shopee Brasil são aceitos.'},
    };
  }
  const safe = safeLink(input);
  if (!safe) {
    return {
      status: 400,
      body: {ok: false, error: 'Cole um link oficial HTTPS de afiliado da Shopee Brasil (s.shopee.com.br).'},
    };
  }

  let u;
  try {
    u = new URL(safe);
  } catch {
    return {
      status: 400,
      body: {ok: false, error: 'Link Shopee inválido.'},
    };
  }
  const host = u.hostname.toLowerCase();
  if (isBlockedSsrfHost(host)) {
    return {
      status: 400,
      body: {ok: false, error: 'Host não permitido.'},
    };
  }

  if (isShopeeAffiliateShortUrl(safe)) {
    let expanded = null;
    if (expand) {
      expanded = await expandShopeeShortUrlDetailed(safe, fetchImpl);
      if (expanded.status === 'blocked') {
        return {
          status: 422,
          body: {
            ok: false,
            isAffiliateLink: false,
            error: 'O link curto redirecionou para um destino não permitido pela política de segurança da Shopee.',
          },
        };
      }
    }
    const okExpanded = expanded?.status === 'ok';
    return {
      status: 200,
      body: {
        ok: true,
        kind: 'affiliate_shortlink',
        isAffiliateLink: true,
        url: safe,
        expandedUrl: okExpanded ? expanded.expandedUrl : null,
        canonicalProductUrl: okExpanded ? expanded.canonicalProductUrl : null,
        shopId: okExpanded ? expanded.shopId : null,
        itemId: okExpanded ? expanded.itemId : null,
      },
    };
  }

  if (ALLOWED_SHOPEE_WEB_HOSTS.has(host)) {
    const {shopId, itemId} = extractShopeeIds(safe);
    return {
      status: 422,
      body: {
        ok: false,
        kind: 'product_url_unaffiliated',
        isAffiliateLink: false,
        shopId,
        itemId,
        canonicalProductUrl: buildCanonicalProductUrl(shopId, itemId),
        affiliatePortalUrl: SHOPEE_AFFILIATE_PORTAL_URL,
        error: 'Links comuns da Shopee não geram comissão automaticamente. Converta-o em Oferta > Link personalizado no portal de afiliados.',
      },
    };
  }

  return {
    status: 400,
    body: {ok: false, error: 'Cole um link oficial HTTPS de afiliado da Shopee Brasil (s.shopee.com.br).'},
  };
}
