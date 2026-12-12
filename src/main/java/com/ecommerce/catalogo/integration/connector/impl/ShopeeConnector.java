package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.controller.dto.ShopeeAffiliateOfferRequest;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorExecutionException;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.ecommerce.catalogo.integration.util.CryptoSigningUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conector Shopee Brasil (Open API GraphQL com assinatura SHA-256 + fluxo curado
 * via Link Personalizado de affiliate.shopee.com.br quando sem Open API).
 */
@Component
public class ShopeeConnector extends AbstractRetailerConnector {

    private static final Logger log = LoggerFactory.getLogger(ShopeeConnector.class);

    public static final String DEFAULT_AFFILIATE_ID = "18334641346";
    public static final String AFFILIATE_CUSTOM_LINK_PORTAL_URL = "https://affiliate.shopee.com.br/offer/custom_link";
    public static final Set<String> ALLOWED_AFFILIATE_HOSTS = Set.of("s.shopee.com.br", "shope.ee", "shp.ee");
    public static final Set<String> ALLOWED_PRODUCT_HOSTS = Set.of("shopee.com.br", "www.shopee.com.br");

    private static final Pattern AFFILIATE_ID_PATTERN = Pattern.compile("^\\d{5,20}$");
    private static final Pattern SHORT_LINK_PATH_PATTERN = Pattern.compile("^/[A-Za-z0-9_-]{4,64}/?$");
    private static final Pattern PRODUCT_PATH_IDS_PATTERN = Pattern.compile("/(?:product|opaanlp)/(\\d+)/(\\d+)");
    private static final Pattern SLUG_PATH_IDS_PATTERN = Pattern.compile("-i\\.(\\d+)\\.(\\d+)");
    private static final Pattern TRACKING_QUERY_PARAM_PATTERN = Pattern.compile(
            "^(?:utm_.*|sp_atk|xptdk|gads_t_sig|mmp_pid|uls_trackid|__mobile__|exp_group)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final int MAX_SHORT_LINK_CACHE_ENTRIES = 5_000;
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final Pattern SHOPEE_IMAGE_HASH_PATTERN = Pattern.compile(
            "^(?:[a-z]{2}-\\d+-[a-z0-9_-]+|[0-9a-f]{32})(?:_tn)?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final String SHOPEE_IMG_CDN_PREFIX = "https://down-br.img.susercontent.com/file/";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Map<String, String> shortLinkCache = new ConcurrentHashMap<>();
    private final Map<String, ShopeeAffiliateOfferRequest> runtimeCuratedOffers = new ConcurrentHashMap<>();
    private volatile List<ShopeeAffiliateOfferRequest> cachedCuratedCatalog;

    public ShopeeConnector(
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper
    ) {
        super(
                RetailerId.SHOPEE,
                properties.getRetailers().getShopee().isEnabled(),
                properties.getRetailers().getShopee().isSandboxMode(),
                properties,
                resilienceExecutor,
                normalizer,
                deduplicator,
                clock
        );
        this.restClient = restClientBuilder.build();
        this.objectMapper = objectMapper;
    }

    public boolean hasOpenApiCredentials() {
        IntegrationProperties.Shopee cfg = properties.getRetailers().getShopee();
        return notBlank(cfg.getAppId()) && notBlank(cfg.getAppSecret());
    }

    public boolean isCuratedCatalogEnabled() {
        return properties.getRetailers().getShopee().isCuratedCatalogEnabled();
    }

    public String getEffectiveAffiliateId() {
        String raw = properties.getRetailers().getShopee().getAffiliateId();
        if (!notBlank(raw)) {
            return null;
        }
        String trimmed = raw.trim();
        return AFFILIATE_ID_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    public boolean hasAffiliateId() {
        return getEffectiveAffiliateId() != null;
    }

    @Override
    public boolean hasRealCredentials() {
        return hasOpenApiCredentials() || isCuratedCatalogEnabled() || hasAffiliateId();
    }

    public String getEffectiveSubId() {
        return sanitizeSubId(properties.getRetailers().getShopee().getSubId());
    }

    public static String sanitizeSubId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "achovitrine";
        }
        String alphanumeric = raw.replaceAll("[^a-zA-Z0-9]", "");
        return alphanumeric.isEmpty() ? "achovitrine" : alphanumeric;
    }

    public static boolean isValidShopeeAffiliateUrl(String rawUrl) {
        return isValidShopeeAffiliateUrl(rawUrl, null);
    }

    public static boolean isValidShopeeAffiliateUrl(String rawUrl, String expectedAffiliateId) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme) || uri.getRawUserInfo() != null || host == null) {
                return false;
            }
            if (AbstractRetailerConnector.isBlockedSsrfHost(host)) {
                return false;
            }
            String normHost = host.toLowerCase(Locale.ROOT);
            if (!ALLOWED_AFFILIATE_HOSTS.contains(normHost)) {
                return false;
            }
            String query = uri.getRawQuery();
            if (query != null && query.toLowerCase(Locale.ROOT).contains("utm_source=shopee_affiliate")) {
                return false;
            }
            String path = uri.getRawPath();
            if (path == null) {
                return false;
            }
            if ("s.shopee.com.br".equals(normHost) && ("/an_redir".equals(path) || "/an_redir/".equals(path))) {
                Map<String, String> params = parseQueryParams(query);
                String originLink = params.get("origin_link");
                String affiliateId = params.get("affiliate_id");
                if (!isValidShopeeProductUrl(originLink)) {
                    return false;
                }
                if (affiliateId == null || !AFFILIATE_ID_PATTERN.matcher(affiliateId).matches()) {
                    return false;
                }
                if (expectedAffiliateId != null && !expectedAffiliateId.isBlank()
                        && !expectedAffiliateId.trim().equals(affiliateId)) {
                    return false;
                }
                return true;
            }
            if ("/an_redir".equalsIgnoreCase(path) || "/an_redir/".equalsIgnoreCase(path)) {
                return false;
            }
            return SHORT_LINK_PATH_PATTERN.matcher(path).matches();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static boolean isShopeeUniversalAffiliateUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String path = uri.getRawPath();
            return "s.shopee.com.br".equalsIgnoreCase(uri.getHost())
                    && ("/an_redir".equals(path) || "/an_redir/".equals(path))
                    && isValidShopeeAffiliateUrl(rawUrl);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String val = eq >= 0 ? pair.substring(eq + 1) : "";
            params.put(
                    URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(val, StandardCharsets.UTF_8)
            );
        }
        return params;
    }

    public static boolean isValidShopeeProductUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme) || uri.getRawUserInfo() != null || host == null) {
                return false;
            }
            if (AbstractRetailerConnector.isBlockedSsrfHost(host)) {
                return false;
            }
            return ALLOWED_PRODUCT_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static String normalizeShopeeImageUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        String candidate = null;
        if (SHOPEE_IMAGE_HASH_PATTERN.matcher(trimmed).matches()) {
            candidate = SHOPEE_IMG_CDN_PREFIX + stripThumbnailSuffix(trimmed);
        } else if (trimmed.startsWith("/file/") || trimmed.startsWith("file/")) {
            String rest = trimmed.startsWith("/") ? trimmed.substring("/file/".length()) : trimmed.substring("file/".length());
            if (!rest.isBlank() && !rest.contains("..") && !rest.contains("://")) {
                candidate = SHOPEE_IMG_CDN_PREFIX + stripThumbnailSuffix(rest);
            }
        } else {
            if (trimmed.startsWith("//")) {
                candidate = "https:" + trimmed;
            } else if (trimmed.regionMatches(true, 0, "http://", 0, 7)) {
                candidate = "https://" + trimmed.substring(7);
            } else {
                candidate = trimmed;
            }
            try {
                URI uri = URI.create(candidate);
                String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
                String path = uri.getPath() != null ? uri.getPath() : "";
                if (("cf.shopee.com.br".equals(host) || "cf.shopee.sg".equals(host))
                        && path.startsWith("/file/") && path.length() > "/file/".length()) {
                    String filePart = stripThumbnailSuffix(path.substring("/file/".length()));
                    candidate = SHOPEE_IMG_CDN_PREFIX + filePart;
                }
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return isValidShopeeImageUrl(candidate) ? candidate : null;
    }

    private static String stripThumbnailSuffix(String filePart) {
        return filePart.endsWith("_tn") ? filePart.substring(0, filePart.length() - 3) : filePart;
    }

    public static boolean isValidShopeeImageUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme) || uri.getRawUserInfo() != null || host == null) {
                return false;
            }
            if (AbstractRetailerConnector.isBlockedSsrfHost(host)) {
                return false;
            }
            String normHost = host.toLowerCase(Locale.ROOT);
            return normHost.equals("susercontent.com")
                    || normHost.endsWith(".susercontent.com")
                    || normHost.endsWith(".shopee.com.br")
                    || normHost.endsWith(".shopee.sg");
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static Optional<String> extractItemId(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return Optional.empty();
        }
        Matcher m1 = PRODUCT_PATH_IDS_PATTERN.matcher(rawUrl);
        if (m1.find()) {
            return Optional.of(m1.group(2));
        }
        Matcher m2 = SLUG_PATH_IDS_PATTERN.matcher(rawUrl);
        if (m2.find()) {
            return Optional.of(m2.group(2));
        }
        return Optional.empty();
    }

    public static Optional<String> extractShopId(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return Optional.empty();
        }
        Matcher m1 = PRODUCT_PATH_IDS_PATTERN.matcher(rawUrl);
        if (m1.find()) {
            return Optional.of(m1.group(1));
        }
        Matcher m2 = SLUG_PATH_IDS_PATTERN.matcher(rawUrl);
        if (m2.find()) {
            return Optional.of(m2.group(1));
        }
        return Optional.empty();
    }

    public String buildPublicSearchUrl(String keyword) {
        if (!notBlank(keyword)) {
            return "https://shopee.com.br/";
        }
        return "https://shopee.com.br/search?keyword="
                + URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8);
    }

    public static String canonicalizeProductOrShopeeUrl(String rawUrl) {
        if (!isValidShopeeProductUrl(rawUrl)) {
            throw new RegraDeNegocioException("URL Shopee inválida para conversão SiteStripe: " + rawUrl);
        }
        String trimmed = rawUrl.trim();
        Optional<String> shopId = extractShopId(trimmed);
        Optional<String> itemId = extractItemId(trimmed);
        if (shopId.isPresent() && itemId.isPresent()) {
            return "https://shopee.com.br/product/" + shopId.get() + "/" + itemId.get();
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new RegraDeNegocioException("URL Shopee inválida para conversão SiteStripe: " + rawUrl);
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = (uri.getRawPath() == null || uri.getRawPath().isBlank()) ? "/" : uri.getRawPath();
        String rawQuery = uri.getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) {
            return "https://" + host + path;
        }
        StringBuilder cleanQuery = new StringBuilder();
        for (String pair : rawQuery.split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                throw new RegraDeNegocioException("Parâmetro inválido na URL Shopee: " + rawKey);
            }
            if (TRACKING_QUERY_PARAM_PATTERN.matcher(decodedKey).matches()) {
                continue;
            }
            if (!cleanQuery.isEmpty()) {
                cleanQuery.append('&');
            }
            cleanQuery.append(pair);
        }
        return "https://" + host + path + (cleanQuery.isEmpty() ? "" : "?" + cleanQuery);
    }

    public static String buildUniversalAffiliateUrl(String targetShopeeUrl, String affiliateId, String subId) {
        if (!notBlank(affiliateId) || !AFFILIATE_ID_PATTERN.matcher(affiliateId.trim()).matches()) {
            throw new RegraDeNegocioException("affiliateId Shopee inválido para gerar Universal Link SiteStripe");
        }
        String canonicalTarget = canonicalizeProductOrShopeeUrl(targetShopeeUrl);
        String safeSubId = sanitizeSubId(subId);
        return "https://s.shopee.com.br/an_redir?origin_link="
                + URLEncoder.encode(canonicalTarget, StandardCharsets.UTF_8)
                + "&affiliate_id=" + URLEncoder.encode(affiliateId.trim(), StandardCharsets.UTF_8)
                + "&sub_id=" + URLEncoder.encode(safeSubId, StandardCharsets.UTF_8);
    }

    private String wrapWithSiteStripeIfConfigured(String targetShopeeUrl) {
        String canonical = canonicalizeProductOrShopeeUrl(targetShopeeUrl);
        if (hasAffiliateId()) {
            return buildUniversalAffiliateUrl(canonical, getEffectiveAffiliateId(), getEffectiveSubId());
        }
        return canonical;
    }

    public String buildSiteStripeSearchUrl(String keyword) {
        if (!notBlank(keyword)) {
            return buildSiteStripeFlashSaleUrl();
        }
        String trimmed = keyword.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            if (isValidShopeeAffiliateUrl(trimmed)) {
                return buildAffiliateUrl(trimmed, null);
            }
            return wrapWithSiteStripeIfConfigured(trimmed);
        }
        return wrapWithSiteStripeIfConfigured(buildPublicSearchUrl(trimmed));
    }

    public String buildSiteStripeFlashSaleUrl() {
        return wrapWithSiteStripeIfConfigured("https://shopee.com.br/flash_sale");
    }

    public String buildSiteStripeCouponsUrl() {
        return wrapWithSiteStripeIfConfigured("https://shopee.com.br/m/cupons-diarios");
    }

    public String buildSiteStripeOfficialStoreUrl() {
        return wrapWithSiteStripeIfConfigured("https://shopee.com.br/m/shopee-oficial");
    }

    public String buildSiteStripe1212Url() {
        return wrapWithSiteStripeIfConfigured("https://shopee.com.br/m/12-12");
    }

    public String buildSiteStripeDailyDealsUrl() {
        return wrapWithSiteStripeIfConfigured("https://shopee.com.br/m/ofertas-do-dia");
    }

    public void registerRuntimeOffers(List<ShopeeAffiliateOfferRequest> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (ShopeeAffiliateOfferRequest item : items) {
            if (item == null) {
                continue;
            }
            String key = resolveOfferKey(item);
            if (key != null) {
                runtimeCuratedOffers.put(key, item);
            }
        }
    }

    private String resolveOfferKey(ShopeeAffiliateOfferRequest item) {
        if (notBlank(item.externalId())) {
            return item.externalId().trim();
        }
        if (notBlank(item.productUrl())) {
            return extractItemId(item.productUrl())
                    .orElseGet(() -> "SHP-" + CryptoSigningUtils.sha256HexLower(item.productUrl().trim()).substring(0, 10));
        }
        return null;
    }

    public Optional<UnifiedOffer> enforceAffiliateUrl(UnifiedOffer offer) {
        if (offer == null || offer.retailer() != RetailerId.SHOPEE) {
            return Optional.ofNullable(offer);
        }
        String expectedAffiliateId = getEffectiveAffiliateId();
        if (isValidShopeeAffiliateUrl(offer.urlAffiliate(), expectedAffiliateId)) {
            return Optional.of(offer);
        }
        if (expectedAffiliateId == null || !isValidShopeeProductUrl(offer.urlOriginal())) {
            return Optional.empty();
        }
        String currentAff = offer.urlAffiliate();
        boolean hasFakeUtm = notBlank(currentAff)
                && currentAff.toLowerCase(Locale.ROOT).contains("utm_source=shopee_affiliate");
        boolean canAutoRebuild = !hasFakeUtm && (!notBlank(currentAff)
                || isValidShopeeProductUrl(currentAff)
                || isShopeeUniversalAffiliateUrl(currentAff));
        if (!canAutoRebuild) {
            return Optional.empty();
        }
        String rebuilt = buildUniversalAffiliateUrl(offer.urlOriginal(), expectedAffiliateId, getEffectiveSubId());
        if (!isValidShopeeAffiliateUrl(rebuilt, expectedAffiliateId)) {
            return Optional.empty();
        }
        return Optional.of(new UnifiedOffer(
                offer.internalId(), offer.retailer(), offer.connectorSource(), offer.dataSourceMode(),
                offer.externalId(), offer.eanGtin(), offer.skuCanonical(), offer.title(),
                offer.urlOriginal(), rebuilt, offer.imageUrl(), offer.pricing(), offer.coupon(),
                offer.category(), offer.rating(), offer.seller(), offer.shipping(), offer.stock(),
                offer.timestamps(), offer.contentHash()
        ));
    }

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        if (!hasOpenApiCredentials()) {
            return executeCuratedCatalogSearch(criteria);
        }
        String safeKeyword = criteria.keyword() == null ? "" : criteria.keyword().trim();
        int safeLimit = Math.max(1, Math.min(50, criteria.limit()));
        int safePage = Math.max(1, criteria.page());
        int listType = safeKeyword.isEmpty() ? 2 : 0;
        int sortType = safeKeyword.isEmpty() ? 2 : 1;
        String gql = """
                query ProductOfferSearch($keyword: String!, $listType: Int!, $sortType: Int!, $page: Int!, $limit: Int!) {
                  productOfferV2(keyword: $keyword, listType: $listType, sortType: $sortType, page: $page, limit: $limit) {
                    nodes {
                      itemId productName price priceMin priceMax priceDiscountRate
                      imageUrl productLink offerLink shopId shopName shopType
                      ratingStar sales soldCount periodEndTime
                    }
                  }
                }
                """;
        Map<String, Object> variables = Map.of(
                "keyword", safeKeyword,
                "listType", listType,
                "sortType", sortType,
                "page", safePage,
                "limit", safeLimit
        );

        JsonNode root = postGraphQl(gql, variables);
        JsonNode nodes = root.path("data").path("productOfferV2").path("nodes");
        if (!nodes.isArray()) {
            return List.of();
        }
        List<UnifiedOffer> offers = new ArrayList<>();
        for (JsonNode node : nodes) {
            offers.add(normalize(node, DataSourceMode.REAL));
        }
        return offers;
    }

    @Override
    protected Optional<UnifiedOffer> executeRealGetOffer(String externalId) {
        String cleanId = externalId.replace("SANDBOX-", "").trim();
        if (!hasOpenApiCredentials()) {
            Instant now = clock.instant();
            return mergeRuntimeAndCuratedCatalog().stream()
                    .filter(item -> isActiveCuratedItem(item, now))
                    .filter(item -> matchesExternalId(item, cleanId))
                    .map(this::safeBuildCuratedOffer)
                    .flatMap(Optional::stream)
                    .findFirst();
        }
        String gql = """
                query ProductOfferLookup($keyword: String!) {
                  productOfferV2(keyword: $keyword, page: 1, limit: 5) {
                    nodes {
                      itemId productName price priceMin priceMax priceDiscountRate
                      imageUrl productLink offerLink shopId shopName shopType
                      ratingStar sales periodEndTime
                    }
                  }
                }
                """;

        JsonNode root = postGraphQl(gql, Map.of("keyword", cleanId));
        JsonNode nodes = root.path("data").path("productOfferV2").path("nodes");
        if (nodes.isArray()) {
            for (JsonNode node : nodes) {
                if (cleanId.equals(node.path("itemId").asText())) {
                    return Optional.of(normalize(node, DataSourceMode.REAL));
                }
            }
        }
        return Optional.empty();
    }

    protected List<UnifiedOffer> executeCuratedCatalogSearch(SearchCriteria criteria) {
        if (!isCuratedCatalogEnabled()) {
            return List.of();
        }
        int limit = Math.max(1, Math.min(200, criteria.limit()));
        String normalizedQuery = normalizeSearchQuery(criteria.keyword());
        Instant now = clock.instant();

        List<UnifiedOffer> results = new ArrayList<>();
        for (ShopeeAffiliateOfferRequest item : mergeRuntimeAndCuratedCatalog()) {
            if (!isActiveCuratedItem(item, now)) {
                continue;
            }
            if (!normalizedQuery.isEmpty() && !matchesCuratedItem(item, normalizedQuery)) {
                continue;
            }
            safeBuildCuratedOffer(item).ifPresent(results::add);
            if (results.size() >= limit) {
                break;
            }
        }
        return results;
    }

    private List<ShopeeAffiliateOfferRequest> mergeRuntimeAndCuratedCatalog() {
        List<ShopeeAffiliateOfferRequest> baseCatalog = loadCuratedCatalog();
        if (runtimeCuratedOffers.isEmpty()) {
            return baseCatalog;
        }
        Map<String, ShopeeAffiliateOfferRequest> merged = new LinkedHashMap<>();
        for (ShopeeAffiliateOfferRequest item : runtimeCuratedOffers.values()) {
            String key = resolveOfferKey(item);
            if (key != null) {
                merged.put(key, item);
            }
        }
        for (ShopeeAffiliateOfferRequest item : baseCatalog) {
            String key = resolveOfferKey(item);
            if (key != null) {
                merged.putIfAbsent(key, item);
            }
        }
        return new ArrayList<>(merged.values());
    }

    protected List<ShopeeAffiliateOfferRequest> loadCuratedCatalog() {
        List<ShopeeAffiliateOfferRequest> cached = cachedCuratedCatalog;
        if (cached != null) {
            return cached;
        }
        try (InputStream in = new ClassPathResource("shopee-affiliate-catalog.json").getInputStream()) {
            ShopeeAffiliateOfferRequest[] items = objectMapper.readValue(in, ShopeeAffiliateOfferRequest[].class);
            List<ShopeeAffiliateOfferRequest> loaded = items == null ? List.of() : List.of(items);
            cachedCuratedCatalog = loaded;
            return loaded;
        } catch (Exception ex) {
            throw new ConnectorExecutionException(RetailerId.SHOPEE,
                    "Falha ao carregar catálogo curado Shopee: " + ex.getMessage(), false, ex);
        }
    }

    private boolean isActiveCuratedItem(ShopeeAffiliateOfferRequest item, Instant now) {
        if (item == null) {
            return false;
        }
        if (item.expiresAt() == null) {
            return true;
        }
        if (item.collectedAt() != null && item.collectedAt().isAfter(item.expiresAt())) {
            return false;
        }
        return item.expiresAt().isAfter(now);
    }

    private boolean matchesExternalId(ShopeeAffiliateOfferRequest item, String cleanId) {
        if (notBlank(item.externalId()) && cleanId.equals(item.externalId().trim())) {
            return true;
        }
        return extractItemId(item.productUrl()).map(cleanId::equals).orElse(false);
    }

    private Optional<UnifiedOffer> safeBuildCuratedOffer(ShopeeAffiliateOfferRequest item) {
        try {
            return Optional.of(buildCuratedOffer(item));
        } catch (RegraDeNegocioException ex) {
            log.warn("Item curado Shopee ignorado (externalId={}): {}", item != null ? item.externalId() : null, ex.getMessage());
            return Optional.empty();
        }
    }

    public UnifiedOffer buildCuratedOffer(ShopeeAffiliateOfferRequest req) {
        if (req == null) {
            throw new RegraDeNegocioException("Payload Shopee obrigatório");
        }
        if (!isValidShopeeProductUrl(req.productUrl())) {
            throw new RegraDeNegocioException("Somente URLs HTTPS oficiais da Shopee Brasil (shopee.com.br) são aceitas em productUrl");
        }
        String productUrl = canonicalizeProductOrShopeeUrl(req.productUrl());
        String affiliateUrl;
        if (notBlank(req.affiliateUrl())) {
            if (!isValidShopeeAffiliateUrl(req.affiliateUrl())) {
                throw new RegraDeNegocioException("affiliateUrl deve ser um link HTTPS válido gerado no portal Shopee (s.shopee.com.br, shope.ee ou shp.ee)");
            }
            affiliateUrl = req.affiliateUrl().trim();
        } else if (hasAffiliateId()) {
            affiliateUrl = buildUniversalAffiliateUrl(productUrl, getEffectiveAffiliateId(), getEffectiveSubId());
        } else {
            throw new RegraDeNegocioException("affiliateUrl é obrigatório quando RETAILER_SHOPEE_AFFILIATE_ID não está configurado");
        }

        Instant now = clock.instant();
        Instant collectedAt = req.collectedAt() != null ? req.collectedAt() : now;
        Instant expiresAt = req.expiresAt() != null ? req.expiresAt() : now.plusSeconds(24 * 3600L);
        if (!expiresAt.isAfter(now)) {
            throw new RegraDeNegocioException("Oferta Shopee vencida ou sem expiresAt válido");
        }
        if (collectedAt.isAfter(expiresAt)) {
            throw new RegraDeNegocioException("collectedAt não pode ser posterior a expiresAt");
        }

        if (req.currentPrice() == null || req.currentPrice().signum() <= 0) {
            throw new RegraDeNegocioException("currentPrice deve ser maior que zero");
        }
        String cleanImageUrl = null;
        if (notBlank(req.imageUrl())) {
            cleanImageUrl = normalizeShopeeImageUrl(req.imageUrl());
            if (cleanImageUrl == null) {
                throw new RegraDeNegocioException("imageUrl deve usar HTTPS em domínio oficial de mídia Shopee");
            }
        }

        String externalId = notBlank(req.externalId())
                ? req.externalId().trim()
                : extractItemId(productUrl).orElseGet(() ->
                        "SHP-" + CryptoSigningUtils.sha256HexLower(productUrl).substring(0, 10).toUpperCase(Locale.ROOT));

        String cleanTitle = notBlank(req.title()) ? req.title().trim() : "Oferta Shopee " + externalId;
        BigDecimal verifiedOriginal = (req.originalPrice() != null && req.originalPrice().compareTo(req.currentPrice()) > 0)
                ? req.originalPrice()
                : null;
        UnifiedOffer.Pricing pricing = buildVerifiedBrlPricing(req.currentPrice(), verifiedOriginal);

        UnifiedOffer.Coupon coupon = null;
        if (notBlank(req.couponCode()) || req.couponDiscountValue() != null) {
            String code = notBlank(req.couponCode()) ? req.couponCode().trim().toUpperCase(Locale.ROOT) : null;
            String desc = notBlank(req.couponDescription())
                    ? req.couponDescription().trim()
                    : (code != null ? "Cupom " + code + " Shopee" : "Cupom Shopee");
            String type = notBlank(req.couponDiscountType())
                    ? req.couponDiscountType().trim().toUpperCase(Locale.ROOT)
                    : (req.couponDiscountValue() != null ? "FIXED" : "PROMO_CODE");
            Instant validUntil = req.couponValidUntil() != null ? req.couponValidUntil() : expiresAt;
            coupon = new UnifiedOffer.Coupon(code, desc, req.couponDiscountValue(), type, validUntil);
        }

        String categorySlug = CategoryTaxonomy.resolve(req.category(), cleanTitle, CategoryTaxonomy.OUTROS);

        UnifiedOffer.Rating rating = (req.rating() != null || req.reviewsCount() != null || req.soldCount() != null)
                ? new UnifiedOffer.Rating(req.rating(), req.reviewsCount(), req.soldCount())
                : null;

        UnifiedOffer.Seller seller = null;
        if (notBlank(req.sellerId()) || notBlank(req.sellerName()) || req.officialStore() != null || notBlank(req.sellerReputation())) {
            boolean official = Boolean.TRUE.equals(req.officialStore());
            String sellerId = notBlank(req.sellerId())
                    ? req.sellerId().trim()
                    : extractShopId(productUrl).orElse(null);
            String reputation = notBlank(req.sellerReputation())
                    ? req.sellerReputation().trim().toUpperCase(Locale.ROOT)
                    : (official ? "OFFICIAL_MALL" : null);
            seller = new UnifiedOffer.Seller(
                    sellerId,
                    notBlank(req.sellerName()) ? req.sellerName().trim() : null,
                    official,
                    reputation
            );
        }

        UnifiedOffer.Shipping shipping = null;
        if (req.freeShipping() != null || req.minShippingCost() != null || notBlank(req.fulfillmentType())) {
            boolean free = Boolean.TRUE.equals(req.freeShipping());
            BigDecimal shipCost = req.minShippingCost() != null
                    ? req.minShippingCost().setScale(2, RoundingMode.HALF_UP)
                    : (free ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null);
            shipping = new UnifiedOffer.Shipping(
                    free,
                    shipCost,
                    notBlank(req.fulfillmentType()) ? req.fulfillmentType().trim() : null
            );
        }

        UnifiedOffer.Stock stock = null;
        if (req.inStock() != null || req.availableQuantity() != null) {
            boolean inStock = req.inStock() != null ? req.inStock() : req.availableQuantity() > 0;
            stock = new UnifiedOffer.Stock(inStock, req.availableQuantity());
        }

        String skuCanonical = deduplicator.computeCanonicalSku(null, cleanTitle);
        String contentHash = normalizer.computeContentHash(
                RetailerId.SHOPEE,
                externalId,
                pricing.currentPrice(),
                coupon != null ? coupon.code() : null,
                stock != null && stock.inStock()
        );

        String connectorSource = isCampaign1212Tag(req.campaignTag()) ? "SHOPEE_CURATED_12_12" : "SHOPEE_CURATED";

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.SHOPEE,
                connectorSource,
                DataSourceMode.REAL,
                externalId,
                null,
                skuCanonical,
                cleanTitle,
                productUrl,
                affiliateUrl,
                cleanImageUrl,
                pricing,
                coupon,
                new UnifiedOffer.Category(null, categorySlug),
                rating,
                seller,
                shipping,
                stock,
                new UnifiedOffer.Timestamps(collectedAt, expiresAt),
                contentHash
        );
    }

    @Override
    public UnifiedOffer normalize(JsonNode rawItem, DataSourceMode mode) {
        String rawId = rawItem.path("itemId").asText("0");
        String externalId = mode == DataSourceMode.SANDBOX && !rawId.startsWith("SANDBOX-")
                ? "SANDBOX-" + rawId
                : rawId;

        String title = rawItem.path("productName").asText("Oferta Shopee");
        BigDecimal currentPrice = parseDecimalOrNull(
                rawItem.path("priceMin").asText(rawItem.path("price").asText(null)));

        BigDecimal explicitOriginal = rawItem.hasNonNull("originalPrice")
                ? parseDecimalOrNull(rawItem.get("originalPrice").asText(null))
                : null;
        BigDecimal verifiedOriginal = null;
        if (currentPrice != null && currentPrice.signum() > 0) {
            if (explicitOriginal != null && explicitOriginal.compareTo(currentPrice) > 0) {
                verifiedOriginal = explicitOriginal;
            } else {
                BigDecimal discountRate = parseDecimalOrNull(rawItem.path("priceDiscountRate").asText(null));
                if (discountRate != null && discountRate.compareTo(BigDecimal.ZERO) > 0
                        && discountRate.compareTo(new BigDecimal("99")) <= 0) {
                    BigDecimal factor = BigDecimal.ONE.subtract(
                            discountRate.divide(ONE_HUNDRED, 4, RoundingMode.HALF_UP));
                    if (factor.signum() > 0) {
                        verifiedOriginal = currentPrice.divide(factor, 2, RoundingMode.HALF_UP);
                    }
                }
            }
        }

        String ean = rawItem.hasNonNull("ean") ? rawItem.get("ean").asText() : null;
        String urlOriginal = sanitizeExternalUrl(rawItem.path("productLink").asText(null));
        String offerLink = rawItem.path("offerLink").asText("");
        String urlAffiliate = null;
        if (isValidShopeeAffiliateUrl(offerLink)) {
            urlAffiliate = offerLink.trim();
        } else if (mode == DataSourceMode.REAL && isEnabled() && urlOriginal != null
                && (hasOpenApiCredentials() || (hasAffiliateId() && isValidShopeeProductUrl(urlOriginal)))) {
            try {
                urlAffiliate = buildAffiliateUrl(urlOriginal, getEffectiveSubId());
            } catch (Exception ex) {
                log.warn("Não foi possível gerar shortLink Shopee para externalId={}: {}", externalId, ex.getMessage());
            }
        }

        String rawImg = rawItem.path("imageUrl").asText(null);
        String imageUrl = normalizeShopeeImageUrl(rawImg);
        if (imageUrl == null) {
            imageUrl = sanitizeExternalUrl(rawImg);
        }
        UnifiedOffer.Pricing pricing = currentPrice != null && currentPrice.signum() > 0
                ? buildVerifiedBrlPricing(currentPrice, verifiedOriginal)
                : null;

        Instant now = clock.instant();
        long endEpoch = rawItem.path("periodEndTime").asLong(0L);
        Instant expiresAt = endEpoch > 0 ? Instant.ofEpochSecond(endEpoch) : null;

        BigDecimal stars = parseDecimalOrNull(rawItem.path("ratingStar").asText(null));
        Integer reviewsCount = rawItem.hasNonNull("reviewsCount") ? rawItem.get("reviewsCount").asInt() : null;
        int rawSales = rawItem.hasNonNull("sales")
                ? rawItem.path("sales").asInt(0)
                : rawItem.path("soldCount").asInt(0);
        Integer soldCount = rawSales > 0 ? rawSales : null;
        UnifiedOffer.Rating rating = (stars != null || reviewsCount != null || soldCount != null)
                ? new UnifiedOffer.Rating(stars, reviewsCount, soldCount)
                : null;

        boolean isOfficial = isOfficialShopType(rawItem.path("shopType"));
        String shopId = rawItem.hasNonNull("shopId") ? rawItem.get("shopId").asText(null) : null;
        String shopName = rawItem.hasNonNull("shopName") ? rawItem.get("shopName").asText(null) : null;
        UnifiedOffer.Seller seller = (shopId != null || shopName != null || isOfficial)
                ? new UnifiedOffer.Seller(shopId, shopName, isOfficial, isOfficial ? "OFFICIAL_MALL" : null)
                : null;

        UnifiedOffer.Shipping shipping = null;
        if (rawItem.hasNonNull("freeShipping") || rawItem.hasNonNull("minShippingCost") || rawItem.hasNonNull("fulfillmentType")) {
            boolean free = rawItem.path("freeShipping").asBoolean(false);
            BigDecimal shipCost = rawItem.hasNonNull("minShippingCost")
                    ? parseDecimalOrNull(rawItem.get("minShippingCost").asText(null))
                    : (free ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null);
            String fulfillment = rawItem.hasNonNull("fulfillmentType") ? rawItem.get("fulfillmentType").asText(null) : null;
            shipping = new UnifiedOffer.Shipping(free, shipCost, fulfillment);
        }

        UnifiedOffer.Stock stock = null;
        if (rawItem.hasNonNull("inStock") || rawItem.hasNonNull("stock") || rawItem.hasNonNull("availableQuantity")) {
            Integer qty = null;
            if (rawItem.hasNonNull("availableQuantity")) {
                qty = rawItem.get("availableQuantity").asInt();
            } else if (rawItem.hasNonNull("stock")) {
                qty = rawItem.get("stock").asInt();
            }
            boolean inStock = rawItem.hasNonNull("inStock")
                    ? rawItem.get("inStock").asBoolean()
                    : (qty != null && qty > 0);
            stock = new UnifiedOffer.Stock(inStock, qty);
        }

        String skuCanonical = deduplicator.computeCanonicalSku(ean, title);
        String contentHash = normalizer.computeContentHash(
                RetailerId.SHOPEE,
                externalId,
                pricing != null ? pricing.currentPrice() : null,
                null,
                stock != null && stock.inStock()
        );

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.SHOPEE,
                mode == DataSourceMode.SANDBOX ? "SHOPEE_SANDBOX" : "SHOPEE_OPEN_API",
                mode,
                externalId,
                ean,
                skuCanonical,
                title,
                urlOriginal,
                urlAffiliate,
                imageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(null,
                        CategoryTaxonomy.resolve(rawItem.path("categoryName").asText(""), title, CategoryTaxonomy.OUTROS)),
                rating,
                seller,
                shipping,
                stock,
                new UnifiedOffer.Timestamps(now, expiresAt),
                contentHash
        );
    }

    static boolean isOfficialShopType(JsonNode shopTypeNode) {
        if (shopTypeNode == null || shopTypeNode.isMissingNode() || shopTypeNode.isNull()) {
            return false;
        }
        if (shopTypeNode.isArray()) {
            for (JsonNode entry : shopTypeNode) {
                if (isOfficialShopTypeScalar(entry)) {
                    return true;
                }
            }
            return false;
        }
        return isOfficialShopTypeScalar(shopTypeNode);
    }

    private static boolean isOfficialShopTypeScalar(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isNumber()) {
            return node.asInt() == 1;
        }
        String text = node.asText("").trim().toUpperCase(Locale.ROOT);
        return "1".equals(text) || "OFFICIAL_SHOP".equals(text) || "OFFICIAL_MALL".equals(text) || "MALL".equals(text);
    }

    private UnifiedOffer.Pricing buildVerifiedBrlPricing(BigDecimal rawCurrent, BigDecimal rawVerifiedOriginal) {
        if (rawVerifiedOriginal != null && rawVerifiedOriginal.compareTo(rawCurrent) > 0) {
            return normalizer.buildPricing(rawCurrent, rawVerifiedOriginal, "BRL", null, null, false);
        }
        BigDecimal currentBrl = normalizer.toBrl(rawCurrent, "BRL");
        return new UnifiedOffer.Pricing(
                "BRL",
                currentBrl,
                null,
                null,
                null,
                null,
                null,
                false,
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
        );
    }

    @Override
    public String buildAffiliateUrl(String originalUrl, String campaignSubId) {
        String cleanOriginal = sanitizeExternalUrl(originalUrl);
        if (cleanOriginal == null) {
            throw new RegraDeNegocioException("originalUrl é obrigatória para gerar link de afiliado");
        }
        String safeSubId = sanitizeSubId(notBlank(campaignSubId) ? campaignSubId : getEffectiveSubId());
        if (isValidShopeeAffiliateUrl(cleanOriginal)) {
            if (isShopeeUniversalAffiliateUrl(cleanOriginal) && hasAffiliateId()) {
                String origin = parseQueryParams(URI.create(cleanOriginal).getRawQuery()).get("origin_link");
                return buildUniversalAffiliateUrl(origin, getEffectiveAffiliateId(), safeSubId);
            }
            return cleanOriginal;
        }
        if (!isSandboxMode() && hasOpenApiCredentials() && isEnabled()) {
            String cacheKey = cleanOriginal + "|" + safeSubId;
            String cached = shortLinkCache.get(cacheKey);
            if (isValidShopeeAffiliateUrl(cached)) {
                return cached;
            }
            String gql = """
                    mutation GenerateShortLink($input: ShortLinkInput!) {
                      generateShortLink(input: $input) {
                        shortLink
                      }
                    }
                    """;
            Map<String, Object> variables = Map.of(
                    "input", Map.of(
                            "originUrl", cleanOriginal,
                            "subIds", List.of(safeSubId)
                    )
            );
            JsonNode root = resilienceExecutor.execute(
                    RetailerId.SHOPEE, getMaxTps(), () -> postGraphQl(gql, variables));
            String shortLink = root.path("data").path("generateShortLink").path("shortLink").asText("");
            if (isValidShopeeAffiliateUrl(shortLink)) {
                if (shortLinkCache.size() >= MAX_SHORT_LINK_CACHE_ENTRIES) {
                    shortLinkCache.clear();
                }
                shortLinkCache.putIfAbsent(cacheKey, shortLink.trim());
                return shortLinkCache.get(cacheKey);
            }
            throw new ConnectorExecutionException(RetailerId.SHOPEE,
                    "Shopee Open API retornou shortLink inválido", false);
        }
        if (!isSandboxMode() && hasAffiliateId() && isEnabled() && isValidShopeeProductUrl(cleanOriginal)) {
            return buildUniversalAffiliateUrl(cleanOriginal, getEffectiveAffiliateId(), safeSubId);
        }
        throw new RegraDeNegocioException(
                "Não é possível gerar link afiliado Shopee sem Open API ou RETAILER_SHOPEE_AFFILIATE_ID; gere o link em Oferta > Link personalizado no portal "
                        + AFFILIATE_CUSTOM_LINK_PORTAL_URL);
    }

    private JsonNode postGraphQl(String query, Map<String, Object> variables) {
        try {
            IntegrationProperties.Shopee cfg = properties.getRetailers().getShopee();
            Map<String, Object> bodyMap = new LinkedHashMap<>();
            bodyMap.put("query", query);
            if (variables != null && !variables.isEmpty()) {
                bodyMap.put("variables", variables);
            }
            String jsonBody = objectMapper.writeValueAsString(bodyMap);
            long timestamp = clock.instant().getEpochSecond();
            String authHeader = CryptoSigningUtils.buildShopeeAuthorizationHeader(
                    cfg.getAppId(), timestamp, jsonBody, cfg.getAppSecret());

            String responseBody = restClient.post()
                    .uri(cfg.getApiUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", authHeader)
                    .body(jsonBody)
                    .retrieve()
                    .body(String.class);

            JsonNode root = objectMapper.readTree(responseBody == null ? "{}" : responseBody);
            if (root.has("errors") && root.get("errors").isArray() && !root.get("errors").isEmpty()) {
                String msg = root.get("errors").get(0).path("message").asText("Erro GraphQL Shopee");
                throw new ConnectorExecutionException(RetailerId.SHOPEE, "Shopee GraphQL erro: " + msg, false);
            }
            return root;
        } catch (ConnectorExecutionException e) {
            throw e;
        } catch (org.springframework.web.client.RestClientException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.SHOPEE, "Erro ao processar resposta Shopee: " + e.getMessage(), false, e);
        }
    }

    static String normalizeSearchQuery(String raw) {
        String norm = normalizeKeyword(raw).replaceAll("\\s+", " ");
        if (norm.isEmpty()) {
            return "";
        }
        return norm.replaceAll("\\bair\\s*f[ry]e[iy]?r?s?\\b", "air fryer")
                .replaceAll("\\bairfryers?\\b", "air fryer")
                .replaceAll("\\bmouse\\s*pads?\\b", "mousepad")
                .replaceAll("\\btvs\\b", "smart tv")
                .trim();
    }

    private static boolean isCampaign1212Tag(String tag) {
        if (!notBlank(tag)) {
            return false;
        }
        String norm = tag.trim().toLowerCase(Locale.ROOT);
        return norm.contains("12.12") || norm.contains("12_12") || norm.contains("1212");
    }

    private static boolean matchesCuratedItem(ShopeeAffiliateOfferRequest item, String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return true;
        }
        boolean hasCoupon = notBlank(item.couponCode()) || item.couponDiscountValue() != null;
        boolean hasPromo = (item.originalPrice() != null && item.currentPrice() != null
                && item.originalPrice().compareTo(item.currentPrice()) > 0) || hasCoupon;
        boolean isOfficial = Boolean.TRUE.equals(item.officialStore());

        String haystack = normalizeKeyword((item.title() == null ? "" : item.title()) + " "
                + (item.category() == null ? "" : item.category()) + " "
                + (item.sellerName() == null ? "" : item.sellerName()) + " "
                + (item.couponCode() == null ? "" : item.couponCode()) + " "
                + (item.couponDescription() == null ? "" : item.couponDescription()));
        if (haystack.contains(normalizedQuery)) {
            return true;
        }
        for (String token : normalizedQuery.split("\\s+")) {
            if (token.isBlank()) {
                continue;
            }
            if (("cupom".equals(token) || "cupons".equals(token)) && hasCoupon) {
                continue;
            }
            if (("promocao".equals(token) || "promocoes".equals(token) || "oferta".equals(token)
                    || "ofertas".equals(token) || "desconto".equals(token)) && hasPromo) {
                continue;
            }
            if ("oficial".equals(token) && isOfficial) {
                continue;
            }
            if ("airfryer".equals(token) && (haystack.contains("air fryer") || haystack.contains("fritadeira"))) {
                continue;
            }
            if ("mousepad".equals(token) && haystack.contains("mouse pad")) {
                continue;
            }
            if (haystack.contains(token)) {
                continue;
            }
            if (token.length() >= 4 && token.endsWith("s")
                    && haystack.contains(token.substring(0, token.length() - 1))) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static String normalizeKeyword(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String ascii = Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "");
        return ascii.toLowerCase(Locale.ROOT).trim();
    }

    @Override
    protected List<UnifiedOffer> executeSandboxSearch(SearchCriteria criteria) {
        try {
            long futureEpoch = clock.instant().plusSeconds(6 * 3600L).getEpochSecond();
            String sampleJson = """
                    [
                      {
                        "itemId": "2481920391",
                        "ean": "7891234567890",
                        "productName": "[SANDBOX] Smartphone Samsung Galaxy S24 256GB 5G Preto",
                        "priceMin": "3499.00",
                        "priceDiscountRate": "25",
                        "imageUrl": "https://cf.shopee.com.br/file/sandbox-s24.jpg",
                        "productLink": "https://shopee.com.br/product/1001/2481920391",
                        "offerLink": "https://s.shopee.com.br/sandboxS24",
                        "shopId": "1001",
                        "shopName": "Samsung Loja Oficial",
                        "shopType": [1],
                        "ratingStar": "4.9",
                        "sales": 1240,
                        "inStock": true,
                        "periodEndTime": %d
                      },
                      {
                        "itemId": "9988112233",
                        "ean": "7899876543210",
                        "productName": "[SANDBOX] Fone Bluetooth JBL Tune 520BT Preto",
                        "priceMin": "199.90",
                        "priceDiscountRate": "30",
                        "imageUrl": "https://cf.shopee.com.br/file/sandbox-jbl520.jpg",
                        "productLink": "https://shopee.com.br/product/1002/9988112233",
                        "offerLink": "https://s.shopee.com.br/sandboxJBL",
                        "shopId": "1002",
                        "shopName": "JBL Oficial",
                        "shopType": [1],
                        "ratingStar": "4.8",
                        "sales": 3890,
                        "inStock": true,
                        "periodEndTime": %d
                      }
                    ]
                    """.formatted(futureEpoch, futureEpoch);
            JsonNode arr = objectMapper.readTree(sampleJson);
            String kw = criteria.keyword().toLowerCase(Locale.ROOT);
            List<UnifiedOffer> list = new ArrayList<>();
            for (JsonNode n : arr) {
                if (kw.isBlank() || n.path("productName").asText("").toLowerCase(Locale.ROOT).contains(kw)) {
                    list.add(normalize(n, DataSourceMode.SANDBOX));
                }
            }
            return list;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.SHOPEE, "Erro no sandbox Shopee: " + e.getClass().getSimpleName() + ": " + e.getMessage(), false, e);
        }
    }

    @Override
    protected Optional<UnifiedOffer> executeSandboxGetOffer(String externalId) {
        String clean = externalId.replace("SANDBOX-", "");
        return executeSandboxSearch(new SearchCriteria("", null, null, null, Set.of(RetailerId.SHOPEE), false, 1, 10))
                .stream()
                .filter(o -> o.externalId().endsWith(clean))
                .findFirst();
    }
}
