import {safeLink} from '../public/domain.js';

export const DEFAULT_SHOPEE_AFFILIATE_ID = '18334641346';
export const DEFAULT_SHOPEE_SUB_ID = 'achovitrine';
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

const AFFILIATE_ID_RE = /^\d{5,20}$/;
const SHORT_LINK_PATH_RE = /^\/[A-Za-z0-9_-]{4,64}\/?$/;
const PRODUCT_PATH_IDS_RE = /\/(?:product|opaanlp)\/(\d+)\/(\d+)/;
const SLUG_PATH_IDS_RE = /-i\.(\d+)\.(\d+)/;
const TRACKING_PARAM_RE = /^(?:utm_.*|sp_atk|xptdk|gads_t_sig|mmp_pid|uls_trackid|__mobile__|exp_group)$/i;

export function sanitizeShopeeAffiliateId(id = DEFAULT_SHOPEE_AFFILIATE_ID) {
  const raw = String(id || '').trim();
  return AFFILIATE_ID_RE.test(raw) ? raw : DEFAULT_SHOPEE_AFFILIATE_ID;
}

export function resolveServerShopeeAffiliateId(env = process.env) {
  const raw = (env.SHOPEE_AFFILIATE_ID || env.RETAILER_SHOPEE_AFFILIATE_ID || DEFAULT_SHOPEE_AFFILIATE_ID).trim();
  return sanitizeShopeeAffiliateId(raw);
}

export function sanitizeShopeeSubId(subId = DEFAULT_SHOPEE_SUB_ID) {
  const clean = String(subId || '').replace(/[^a-zA-Z0-9]/g, '');
  return clean || DEFAULT_SHOPEE_SUB_ID;
}

export function resolveServerShopeeSubId(env = process.env) {
  const raw = (env.SHOPEE_SUB_ID || env.RETAILER_SHOPEE_SUB_ID || DEFAULT_SHOPEE_SUB_ID).trim();
  return sanitizeShopeeSubId(raw);
}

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
  if (u.pathname === '/an_redir' || u.pathname === '/an_redir/') {
    return false;
  }
  if (!SHORT_LINK_PATH_RE.test(u.pathname)) {
    return false;
  }
  return !u.search.toLowerCase().includes('utm_source=shopee_affiliate');
}

export function isShopeeUniversalAffiliateUrl(rawUrl) {
  const safe = safeLink(String(rawUrl || '').trim());
  if (!safe) return false;
  let u;
  try {
    u = new URL(safe);
  } catch {
    return false;
  }
  const host = u.hostname.toLowerCase();
  if (isBlockedSsrfHost(host) || host !== 's.shopee.com.br') {
    return false;
  }
  if (u.pathname !== '/an_redir' && u.pathname !== '/an_redir/') {
    return false;
  }
  if (u.search.toLowerCase().includes('utm_source=shopee_affiliate')) {
    return false;
  }
  const originLink = u.searchParams.get('origin_link');
  const affiliateId = u.searchParams.get('affiliate_id');
  if (!originLink || !AFFILIATE_ID_RE.test(String(affiliateId || '').trim())) {
    return false;
  }
  const safeOrigin = safeLink(originLink);
  if (!safeOrigin) return false;
  try {
    const originHost = new URL(safeOrigin).hostname.toLowerCase();
    return !isBlockedSsrfHost(originHost) && ALLOWED_SHOPEE_WEB_HOSTS.has(originHost);
  } catch {
    return false;
  }
}

export function canonicalizeShopeeOriginUrl(rawUrl) {
  const safe = safeLink(String(rawUrl || '').trim());
  if (!safe) return null;
  let u;
  try {
    u = new URL(safe);
  } catch {
    return null;
  }
  const host = u.hostname.toLowerCase();
  if (isBlockedSsrfHost(host) || !ALLOWED_SHOPEE_WEB_HOSTS.has(host)) {
    return null;
  }
  const {shopId, itemId} = extractShopeeIds(safe);
  if (shopId && itemId) {
    return `https://shopee.com.br/product/${shopId}/${itemId}`;
  }
  const cleaned = new URL(`https://${host}${u.pathname || '/'}`);
  for (const [k, v] of u.searchParams.entries()) {
    if (!TRACKING_PARAM_RE.test(k)) {
      cleaned.searchParams.append(k, v);
    }
  }
  return cleaned.href;
}

function buildShopeeUniversalUrl(originUrl, affiliateId = DEFAULT_SHOPEE_AFFILIATE_ID, subId = DEFAULT_SHOPEE_SUB_ID) {
  const canonical = canonicalizeShopeeOriginUrl(originUrl);
  if (!canonical) return null;
  const safeAffId = sanitizeShopeeAffiliateId(affiliateId);
  const safeSubId = sanitizeShopeeSubId(subId);
  return `https://s.shopee.com.br/an_redir?origin_link=${encodeURIComponent(canonical)}&affiliate_id=${encodeURIComponent(safeAffId)}&sub_id=${encodeURIComponent(safeSubId)}`;
}

export function buildShopeeSiteStripeUrl(
  input = '',
  affiliateId = DEFAULT_SHOPEE_AFFILIATE_ID,
  subId = DEFAULT_SHOPEE_SUB_ID,
) {
  const safeAffId = sanitizeShopeeAffiliateId(affiliateId);
  const safeSubId = sanitizeShopeeSubId(subId);
  const raw = String(input || '').trim();
  if (!raw) {
    return buildShopeeUniversalUrl('https://shopee.com.br/flash_sale', safeAffId, safeSubId);
  }
  if (/^https?:\/\//i.test(raw)) {
    const safe = safeLink(raw);
    if (safe) {
      if (isShopeeUniversalAffiliateUrl(safe)) {
        const origin = new URL(safe).searchParams.get('origin_link');
        return buildShopeeUniversalUrl(origin, safeAffId, safeSubId) || safe;
      }
      if (isShopeeAffiliateShortUrl(safe)) {
        return safe;
      }
      const wrapped = buildShopeeUniversalUrl(safe, safeAffId, safeSubId);
      if (wrapped) return wrapped;
    }
  }
  return buildShopeeUniversalUrl(
    `https://shopee.com.br/search?keyword=${encodeURIComponent(raw)}`,
    safeAffId,
    safeSubId,
  );
}

export function shopeeSiteStripeShortcuts(
  affiliateId = DEFAULT_SHOPEE_AFFILIATE_ID,
  subId = DEFAULT_SHOPEE_SUB_ID,
) {
  const a = sanitizeShopeeAffiliateId(affiliateId);
  const s = sanitizeShopeeSubId(subId);
  return [
    {id: '1212', label: '12.12 Shopee', path: '/api/shopee/go?shortcut=1212', url: buildShopeeUniversalUrl('https://shopee.com.br/m/12-12', a, s)},
    {id: 'daily', label: 'Ofertas do Dia', path: '/api/shopee/go?shortcut=daily', url: buildShopeeUniversalUrl('https://shopee.com.br/m/ofertas-do-dia', a, s)},
    {id: 'deals', label: 'Ofertas Relâmpago', path: '/api/shopee/go?shortcut=deals', url: buildShopeeUniversalUrl('https://shopee.com.br/flash_sale', a, s)},
    {id: 'coupons', label: 'Cupons do Dia', path: '/api/shopee/go?shortcut=coupons', url: buildShopeeUniversalUrl('https://shopee.com.br/m/cupons-diarios', a, s)},
    {id: 'official', label: 'Shopee Oficial', path: '/api/shopee/go?shortcut=official', url: buildShopeeUniversalUrl('https://shopee.com.br/m/shopee-oficial', a, s)},
    {id: 'celulares', label: 'Celulares', path: '/api/shopee/go?q=smartphone', url: buildShopeeSiteStripeUrl('smartphone', a, s)},
    {id: 'informatica', label: 'Informática', path: '/api/shopee/go?q=notebook+ssd+monitor', url: buildShopeeSiteStripeUrl('notebook ssd monitor', a, s)},
    {id: 'casa', label: 'Casa & Cozinha', path: '/api/shopee/go?q=air+fryer+cafeteira', url: buildShopeeSiteStripeUrl('air fryer cafeteira', a, s)},
  ];
}

export function buildShopeeSearchShareData(
  query = '',
  affiliateId = DEFAULT_SHOPEE_AFFILIATE_ID,
  subId = DEFAULT_SHOPEE_SUB_ID,
) {
  const url = buildShopeeSiteStripeUrl(query, affiliateId, subId);
  const q = String(query || '').trim();
  const title = q ? `Busca Shopee: ${q} · Achô` : 'Ofertas Relâmpago na Shopee · Achô';
  const text = q
    ? `Achô na Shopee: confira "${q}" com nosso link de afiliado`
    : 'Achô na Shopee: confira as Ofertas Relâmpago na Shopee Brasil';
  return {title, text, url, whatsappUrl: `https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`};
}

function buildSupportShare(url, label = '') {
  const clean = String(label || '').trim();
  const text = clean
    ? `Confira "${clean}" na Shopee Brasil pelo link do Achô`
    : 'Compre na Shopee Brasil apoiando o Achô (mesmo preço pra você!)';
  return {
    text,
    whatsappUrl: `https://wa.me/?text=${encodeURIComponent(`${text}\n${url}`)}`,
  };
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

  if (isShopeeUniversalAffiliateUrl(safe)) {
    const originLink = new URL(safe).searchParams.get('origin_link') || '';
    const canonicalOrigin = canonicalizeShopeeOriginUrl(originLink);
    const {shopId, itemId} = extractShopeeIds(originLink);
    return {
      status: 200,
      body: {
        ok: true,
        kind: 'affiliate_universal_link',
        isAffiliateLink: true,
        url: safe,
        expandedUrl: originLink || null,
        canonicalProductUrl: buildCanonicalProductUrl(shopId, itemId) || canonicalOrigin,
        shopId,
        itemId,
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

export async function resolveShopeeSiteStripeLink(
  rawInput,
  {
    affiliateId = DEFAULT_SHOPEE_AFFILIATE_ID,
    subId = DEFAULT_SHOPEE_SUB_ID,
    fetchImpl = fetch,
    expand = true,
  } = {},
) {
  const input = String(rawInput || '').trim();
  if (/^http:\/\//i.test(input)) {
    return {
      status: 400,
      body: {ok: false, error: 'Somente links HTTPS da Shopee Brasil são aceitos.'},
    };
  }
  if (/^https:\/\//i.test(input)) {
    const safe = safeLink(input);
    if (!safe) {
      return {
        status: 400,
        body: {ok: false, error: 'Cole um link oficial da Shopee Brasil (shopee.com.br ou s.shopee.com.br) ou digite o produto/cupom.'},
      };
    }
    let u;
    try {
      u = new URL(safe);
    } catch {
      return {status: 400, body: {ok: false, error: 'Link Shopee inválido.'}};
    }
    const host = u.hostname.toLowerCase();
    if (isBlockedSsrfHost(host) || !ALLOWED_SHOPEE_REDIRECT_HOSTS.has(host)) {
      return {
        status: 400,
        body: {ok: false, error: 'Cole um link oficial da Shopee Brasil (shopee.com.br ou s.shopee.com.br) ou digite o produto/cupom.'},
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
              error: 'O link curto redirecionou para um destino não permitido pela política de segurança da Shopee.',
            },
          };
        }
      }
      if (expanded?.status === 'ok') {
        const target = expanded.canonicalProductUrl || expanded.expandedUrl;
        const url = buildShopeeSiteStripeUrl(target, affiliateId, subId);
        const label = expanded.itemId ? `Produto Shopee ${expanded.itemId}` : '';
        const share = buildSupportShare(url, label);
        return {
          status: 200,
          body: {
            ok: true,
            kind: expanded.itemId ? 'product' : 'shortlink',
            shopId: expanded.shopId || null,
            itemId: expanded.itemId || null,
            resolvedFromShortLink: true,
            url,
            shareText: share.text,
            whatsappUrl: share.whatsappUrl,
          },
        };
      }
      const share = buildSupportShare(safe, '');
      return {
        status: 200,
        body: {
          ok: true,
          kind: 'shortlink',
          shopId: null,
          itemId: null,
          resolvedFromShortLink: false,
          url: safe,
          shareText: share.text,
          whatsappUrl: share.whatsappUrl,
        },
      };
    }

    if (isShopeeUniversalAffiliateUrl(safe)) {
      const originLink = new URL(safe).searchParams.get('origin_link') || '';
      const {shopId, itemId} = extractShopeeIds(originLink);
      const url = buildShopeeSiteStripeUrl(safe, affiliateId, subId);
      const label = itemId ? `Produto Shopee ${itemId}` : '';
      const share = buildSupportShare(url, label);
      return {
        status: 200,
        body: {
          ok: true,
          kind: itemId ? 'product' : 'shopee_url',
          shopId,
          itemId,
          resolvedFromShortLink: false,
          url,
          shareText: share.text,
          whatsappUrl: share.whatsappUrl,
        },
      };
    }

    if (isShopeeUniversalAffiliateUrl(safe)) {
    const originLink = new URL(safe).searchParams.get('origin_link') || '';
    const canonicalOrigin = canonicalizeShopeeOriginUrl(originLink);
    const {shopId, itemId} = extractShopeeIds(originLink);
    return {
      status: 200,
      body: {
        ok: true,
        kind: 'affiliate_universal_link',
        isAffiliateLink: true,
        url: safe,
        expandedUrl: originLink || null,
        canonicalProductUrl: buildCanonicalProductUrl(shopId, itemId) || canonicalOrigin,
        shopId,
        itemId,
      },
    };
  }

  if (ALLOWED_SHOPEE_WEB_HOSTS.has(host)) {
      const {shopId, itemId} = extractShopeeIds(safe);
      const url = buildShopeeSiteStripeUrl(safe, affiliateId, subId);
      const label = itemId ? `Produto Shopee ${itemId}` : '';
      const share = buildSupportShare(url, label);
      return {
        status: 200,
        body: {
          ok: true,
          kind: itemId ? 'product' : 'shopee_url',
          shopId,
          itemId,
          resolvedFromShortLink: false,
          url,
          shareText: share.text,
          whatsappUrl: share.whatsappUrl,
        },
      };
    }

    return {
      status: 400,
      body: {ok: false, error: 'Cole um link oficial da Shopee Brasil (shopee.com.br ou s.shopee.com.br) ou digite o produto/cupom.'},
    };
  }

  const url = buildShopeeSiteStripeUrl(input, affiliateId, subId);
  const share = buildSupportShare(url, input);
  return {
    status: 200,
    body: {
      ok: true,
      kind: input ? 'search' : 'empty',
      shopId: null,
      itemId: null,
      resolvedFromShortLink: false,
      url,
      shareText: share.text,
      whatsappUrl: share.whatsappUrl,
    },
  };
}
