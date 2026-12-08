const DEFAULT_FILTER_QUERY = '/api/v1/filter/offers?status=APPROVED&onlyNotExpired=true&onlyInStock=true&sort=recent&size=200';
const DEFAULT_SEARCH_COLLECT_PATH = '/ofertas/coletar-e-filtrar?limite=50';

function parseBoundedMs(raw, fallback, min) {
  const parsed = Number(raw ?? fallback);
  return Number.isFinite(parsed) ? Math.max(min, parsed) : fallback;
}

/** Resolve URLs e credenciais das APIs upstream (Filtros e Busca) a partir de variáveis explícitas ou service bindings. */
export function resolveUpstreamConfig(env = process.env) {
  const explicitUrl = env.API_URL?.trim();
  const bindingBase = env.FILTER_SERVICE_URL?.trim();
  let upstreamUrl;
  if (explicitUrl) {
    upstreamUrl = explicitUrl;
  } else if (bindingBase) {
    upstreamUrl = new URL(DEFAULT_FILTER_QUERY, bindingBase).href;
  }

  const explicitSearchUrl = env.SEARCH_API_URL?.trim();
  const searchBindingBase = env.SEARCH_SERVICE_URL?.trim();
  let searchCollectUrl;
  if (explicitSearchUrl) {
    searchCollectUrl = explicitSearchUrl;
  } else if (searchBindingBase) {
    searchCollectUrl = new URL(DEFAULT_SEARCH_COLLECT_PATH, searchBindingBase).href;
  }

  return {
    upstreamUrl,
    searchCollectUrl,
    apiKey: env.API_KEY?.trim() || env.FILTER_INTERNAL_API_KEY?.trim() || '',
    searchApiKey:
      env.SEARCH_API_KEY?.trim() ||
      env.SEARCH_INTERNAL_API_KEY?.trim() ||
      env.FILTER_INTERNAL_API_KEY?.trim() ||
      env.API_KEY?.trim() ||
      '',
    timeoutMs: parseBoundedMs(env.UPSTREAM_TIMEOUT_MS, 45000, 1000),
    collectTimeoutMs: parseBoundedMs(env.COLLECT_TIMEOUT_MS, 50000, 1000),
    collectCooldownMs: parseBoundedMs(env.COLLECT_COOLDOWN_MS, 15000, 0),
    autoCollectIntervalMs: parseBoundedMs(env.AUTO_COLLECT_INTERVAL_MS, 1800000, 60000),
  };
}
