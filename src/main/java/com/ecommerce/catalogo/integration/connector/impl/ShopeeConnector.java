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

    public static final String AFFILIATE_CUSTOM_LINK_PORTAL_URL = "https://affiliate.shopee.com.br/offer/custom_link";
    public static final Set<String> ALLOWED_AFFILIATE_HOSTS = Set.of("s.shopee.com.br", "shope.ee", "shp.ee");
    public static final Set<String> ALLOWED_PRODUCT_HOSTS = Set.of("shopee.com.br", "www.shopee.com.br");

    private static final Pattern SHORT_LINK_PATH_PATTERN = Pattern.compile("^/[A-Za-z0-9_-]{4,64}/?$");
    private static final Pattern PRODUCT_PATH_IDS_PATTERN = Pattern.compile("/product/(\\d+)/(\\d+)");
    private static final Pattern SLUG_PATH_IDS_PATTERN = Pattern.compile("-i\\.(\\d+)\\.(\\d+)");
    private static final int MAX_SHORT_LINK_CACHE_ENTRIES = 5_000;
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Map<String, String> shortLinkCache = new ConcurrentHashMap<>();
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

    @Override
    public boolean hasRealCredentials() {
        return hasOpenApiCredentials() || isCuratedCatalogEnabled();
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
            String path = uri.getRawPath();
            if (path == null || !SHORT_LINK_PATH_PATTERN.matcher(path).matches()) {
                return false;
            }
            String query = uri.getRawQuery();
            return query == null || !query.toLowerCase(Locale.ROOT).contains("utm_source=shopee_affiliate");
        } catch (IllegalArgumentException ex) {
            return false;
        }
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

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        if (!hasOpenApiCredentials()) {
            return executeCuratedCatalogSearch(criteria);
        }
        String safeKeyword = criteria.keyword() == null ? "" : criteria.keyword().trim();
        int safeLimit = Math.max(1, Math.min(50, criteria.limit()));
        int safePage = Math.max(1, criteria.page());
        String gql = """
                query ProductOfferSearch($keyword: String!, $page: Int!, $limit: Int!) {
                  productOfferV2(keyword: $keyword, page: $page, limit: $limit) {
                    nodes {
                      itemId productName price priceMin priceMax priceDiscountRate
                      imageUrl productLink offerLink shopId shopName shopType
                      ratingStar sales periodEndTime
                    }
                  }
                }
                """;
        Map<String, Object> variables = Map.of(
                "keyword", safeKeyword,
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
            return loadCuratedCatalog().stream()
                    .filter(item -> isActiveCuratedItem(item, now))
                    .filter(item -> matchesExternalId(item, cleanId))
                    .map(item -> safeBuildCuratedOffer(item, true))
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
        int limit = Math.max(1, Math.min(50, criteria.limit()));
        String normalizedQuery = normalizeKeyword(criteria.keyword());
        Instant now = clock.instant();

        List<UnifiedOffer> results = new ArrayList<>();
        for (ShopeeAffiliateOfferRequest item : loadCuratedCatalog()) {
            if (!isActiveCuratedItem(item, now)) {
                continue;
            }
            if (!normalizedQuery.isEmpty() && !matchesCuratedItem(item, normalizedQuery)) {
                continue;
            }
            safeBuildCuratedOffer(item, true).ifPresent(results::add);
            if (results.size() >= limit) {
                break;
            }
        }
        return results;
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
        if (item == null || item.collectedAt() == null || item.expiresAt() == null) {
            return false;
        }
        if (item.collectedAt().isAfter(item.expiresAt())) {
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

    private Optional<UnifiedOffer> safeBuildCuratedOffer(ShopeeAffiliateOfferRequest item, boolean requireExplicitCollectedAt) {
        try {
            return Optional.of(buildCuratedOffer(item, requireExplicitCollectedAt));
        } catch (RegraDeNegocioException ex) {
            log.warn("Item curado Shopee ignorado (externalId={}): {}", item != null ? item.externalId() : null, ex.getMessage());
            return Optional.empty();
        }
    }

    public UnifiedOffer buildCuratedOffer(ShopeeAffiliateOfferRequest req) {
        return buildCuratedOffer(req, false);
    }

    private UnifiedOffer buildCuratedOffer(ShopeeAffiliateOfferRequest req, boolean requireExplicitCollectedAt) {
        if (req == null) {
            throw new RegraDeNegocioException("Payload Shopee obrigatório");
        }
        if (!isValidShopeeProductUrl(req.productUrl())) {
            throw new RegraDeNegocioException("Somente URLs HTTPS oficiais da Shopee Brasil (shopee.com.br) são aceitas em productUrl");
        }
        if (!isValidShopeeAffiliateUrl(req.affiliateUrl())) {
            throw new RegraDeNegocioException("affiliateUrl deve ser um link HTTPS válido gerado no portal Shopee (s.shopee.com.br, shope.ee ou shp.ee)");
        }
        String productUrl = req.productUrl().trim();
        String affiliateUrl = req.affiliateUrl().trim();

        Instant now = clock.instant();
        Instant collectedAt = req.collectedAt();
        if (collectedAt == null) {
            if (requireExplicitCollectedAt) {
                throw new RegraDeNegocioException("collectedAt é obrigatório no catálogo curado Shopee");
            }
            collectedAt = now;
        }
        Instant expiresAt = req.expiresAt();
        if (expiresAt == null || !expiresAt.isAfter(now)) {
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
            if (!isValidShopeeImageUrl(req.imageUrl())) {
                throw new RegraDeNegocioException("imageUrl deve usar HTTPS em domínio oficial de mídia Shopee");
            }
            cleanImageUrl = req.imageUrl().trim();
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
        if (notBlank(req.sellerId()) || notBlank(req.sellerName()) || req.officialStore() != null) {
            boolean official = Boolean.TRUE.equals(req.officialStore());
            String sellerId = notBlank(req.sellerId())
                    ? req.sellerId().trim()
                    : extractShopId(productUrl).orElse(null);
            seller = new UnifiedOffer.Seller(
                    sellerId,
                    notBlank(req.sellerName()) ? req.sellerName().trim() : null,
                    official,
                    official ? "OFFICIAL_MALL" : null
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

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.SHOPEE,
                "SHOPEE_CURATED",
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
        } else if (mode == DataSourceMode.REAL && hasOpenApiCredentials() && isEnabled() && urlOriginal != null) {
            try {
                urlAffiliate = buildAffiliateUrl(urlOriginal, getEffectiveSubId());
            } catch (Exception ex) {
                log.warn("Não foi possível gerar shortLink Shopee para externalId={}: {}", externalId, ex.getMessage());
            }
        }

        String imageUrl = sanitizeExternalUrl(rawItem.path("imageUrl").asText(null));
        UnifiedOffer.Pricing pricing = currentPrice != null && currentPrice.signum() > 0
                ? buildVerifiedBrlPricing(currentPrice, verifiedOriginal)
                : null;

        Instant now = clock.instant();
        long endEpoch = rawItem.path("periodEndTime").asLong(0L);
        Instant expiresAt = endEpoch > 0 ? Instant.ofEpochSecond(endEpoch) : null;

        BigDecimal stars = parseDecimalOrNull(rawItem.path("ratingStar").asText(null));
        Integer reviewsCount = rawItem.hasNonNull("reviewsCount") ? rawItem.get("reviewsCount").asInt() : null;
        int rawSales = rawItem.path("sales").asInt(0);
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
        if (isValidShopeeAffiliateUrl(cleanOriginal)) {
            return cleanOriginal;
        }
        String safeSubId = sanitizeSubId(notBlank(campaignSubId) ? campaignSubId : getEffectiveSubId());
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
        throw new RegraDeNegocioException(
                "Não é possível gerar link afiliado Shopee sem Open API configurada; gere o link em Oferta > Link personalizado no portal "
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

    private static boolean matchesCuratedItem(ShopeeAffiliateOfferRequest item, String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return true;
        }
        String haystack = normalizeKeyword((item.title() == null ? "" : item.title()) + " "
                + (item.category() == null ? "" : item.category()) + " "
                + (item.sellerName() == null ? "" : item.sellerName()));
        if (haystack.contains(normalizedQuery)) {
            return true;
        }
        for (String token : normalizedQuery.split("\\s+")) {
            if (token.isBlank()) {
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
