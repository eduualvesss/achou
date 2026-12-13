package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.controller.dto.MercadoLivreAffiliateOfferRequest;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conector Oficial Mercado Livre Brasil (MLB) — OAuth 2.0 Bearer + Auto-Refresh Token,
 * busca configurável em /sites/MLB/search, filtros de desconto real/estoque/reputação,
 * suporte a links curtos oficiais meli.la e parâmetros validados matt_tool + matt_word.
 */
@Component
public class MercadoLivreConnector extends AbstractRetailerConnector {

    private static final Logger log = LoggerFactory.getLogger(MercadoLivreConnector.class);
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final Pattern MLB_ID_IN_URL = Pattern.compile("(?i)(MLB-?\\d{6,15})");
    private static final Pattern SHORT_PATH = Pattern.compile("^/[A-Za-z0-9_-]{3,40}/?$");
    private static final Set<String> BAD_LEVEL_PREFIXES = Set.of("1_red", "2_orange");

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Map<String, MercadoLivreAffiliateOfferRequest> runtimeCuratedOffers = new ConcurrentHashMap<>();
    private volatile String activeAccessToken;
    private volatile String activeRefreshToken;

    @Autowired
    public MercadoLivreConnector(
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper
    ) {
        super(
                RetailerId.MERCADO_LIVRE,
                properties.getRetailers().getMercadolivre().isEnabled(),
                properties.getRetailers().getMercadolivre().isSandboxMode(),
                properties,
                resilienceExecutor,
                normalizer,
                deduplicator,
                clock
        );
        this.restClient = restClientBuilder.build();
        this.objectMapper = objectMapper;
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        this.activeAccessToken = cfg.getAccessToken();
        this.activeRefreshToken = cfg.getRefreshToken();
    }

    @Override
    protected double getMaxTps() {
        return 2.0;
    }

    public boolean hasOAuthCredentials() {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        boolean hasDirectToken = notBlank(cfg.getAccessToken()) || notBlank(activeAccessToken);
        boolean canRefresh = notBlank(cfg.getClientId())
                && notBlank(cfg.getClientSecret())
                && (notBlank(cfg.getRefreshToken()) || notBlank(activeRefreshToken));
        return hasDirectToken || canRefresh;
    }

    @Override
    public boolean hasRealCredentials() {
        return hasOAuthCredentials() || !runtimeCuratedOffers.isEmpty();
    }

    public boolean hasAffiliateAttributionConfig() {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        return notBlank(cfg.getAffiliateTool()) && notBlank(cfg.getAffiliateWord());
    }

    public void registerRuntimeOffers(List<MercadoLivreAffiliateOfferRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return;
        }
        for (MercadoLivreAffiliateOfferRequest req : requests) {
            if (req == null) {
                continue;
            }
            String key = resolveRequestKey(req);
            if (key != null) {
                runtimeCuratedOffers.put(key, req);
            }
        }
    }

    public List<UnifiedOffer> listRuntimeCuratedOffers(String keyword, int limit) {
        if (runtimeCuratedOffers.isEmpty()) {
            return List.of();
        }
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        List<UnifiedOffer> list = new ArrayList<>();
        for (MercadoLivreAffiliateOfferRequest req : runtimeCuratedOffers.values()) {
            if (!kw.isEmpty() && (req.title() == null || !req.title().toLowerCase(Locale.ROOT).contains(kw))) {
                continue;
            }
            try {
                list.add(buildCuratedOffer(req));
                if (list.size() >= limit) {
                    break;
                }
            } catch (RegraDeNegocioException ex) {
                log.warn("[MERCADO_LIVRE] Oferta curada ignorada ({}): {}", req.externalId(), ex.getMessage());
            }
        }
        return list;
    }

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        int maxAllowed = Math.max(1, Math.min(criteria.limit(), properties.getRetailers().getMercadolivre().getMaxItemsPerSync()));
        List<UnifiedOffer> curated = listRuntimeCuratedOffers(criteria.keyword(), maxAllowed);
        if (!hasOAuthCredentials()) {
            return curated;
        }

        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        List<String> terms = resolveSearchTerms(criteria.keyword(), cfg);
        List<String> categories = parseCsv(cfg.getCategoryIds());
        BigDecimal minDiscount = resolveMinDiscount(criteria, cfg);

        Map<String, UnifiedOffer> dedupById = new LinkedHashMap<>();
        for (UnifiedOffer c : curated) {
            dedupById.put(c.externalId(), c);
        }

        int remaining = maxAllowed - dedupById.size();
        if (remaining <= 0) {
            return new ArrayList<>(dedupById.values());
        }

        if (!categories.isEmpty() && (criteria.keyword() == null || criteria.keyword().isBlank())) {
            for (String catId : categories) {
                if (dedupById.size() >= maxAllowed) {
                    break;
                }
                fetchMlbSearch(null, catId, criteria.page(), Math.min(50, maxAllowed), minDiscount, cfg.isRequireGoodReputation())
                        .forEach(o -> dedupById.putIfAbsent(o.externalId(), o));
            }
        } else {
            for (String term : terms) {
                if (dedupById.size() >= maxAllowed) {
                    break;
                }
                String catId = categories.isEmpty() ? null : categories.get(0);
                fetchMlbSearch(term, catId, criteria.page(), Math.min(50, maxAllowed), minDiscount, cfg.isRequireGoodReputation())
                        .forEach(o -> dedupById.putIfAbsent(o.externalId(), o));
            }
        }

        return dedupById.values().stream().limit(maxAllowed).toList();
    }

    private List<UnifiedOffer> fetchMlbSearch(
            String query,
            String categoryId,
            int page,
            int limit,
            BigDecimal minDiscountPct,
            boolean requireGoodReputation
    ) {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        int safeLimit = Math.max(1, Math.min(50, limit));
        int offset = Math.min(950, Math.max(0, (page - 1) * safeLimit));

        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(cfg.getApiUrl() + "/sites/MLB/search")
                .queryParam("limit", safeLimit)
                .queryParam("offset", offset);
        if (notBlank(query)) {
            builder.queryParam("q", query.trim());
        }
        if (notBlank(categoryId)) {
            builder.queryParam("category", categoryId.trim());
        }

        JsonNode root = getAuthenticatedJson(builder.build().encode().toUri(), "/sites/MLB/search");
        JsonNode results = root.path("results");
        if (!results.isArray()) {
            return List.of();
        }
        List<UnifiedOffer> offers = new ArrayList<>();
        for (JsonNode item : results) {
            if (!passesQualityFilters(item, minDiscountPct, requireGoodReputation)) {
                continue;
            }
            offers.add(normalize(item, DataSourceMode.REAL));
        }
        return offers;
    }

    private boolean passesQualityFilters(JsonNode item, BigDecimal minDiscountPct, boolean requireGoodReputation) {
        if (item == null) {
            return false;
        }
        int qty = item.path("available_quantity").asInt(1);
        String status = item.path("status").asText("active");
        if (qty <= 0 || "paused".equalsIgnoreCase(status) || "closed".equalsIgnoreCase(status)) {
            return false;
        }
        BigDecimal price = parseDecimalOrNull(item.path("price").asText(null));
        BigDecimal origPrice = item.hasNonNull("original_price")
                ? parseDecimalOrNull(item.path("original_price").asText(null))
                : null;
        if (price == null || price.signum() <= 0 || origPrice == null || origPrice.compareTo(price) <= 0) {
            return false;
        }
        BigDecimal discountPct = ONE_HUNDRED.multiply(
                BigDecimal.ONE.subtract(price.divide(origPrice, 6, RoundingMode.HALF_UP))
        );
        if (discountPct.compareTo(minDiscountPct) < 0) {
            return false;
        }
        if (requireGoodReputation && !hasAcceptableReputation(item)) {
            return false;
        }
        return true;
    }

    private boolean hasAcceptableReputation(JsonNode item) {
        String levelId = item.path("seller").path("seller_reputation").path("level_id").asText("");
        if (notBlank(levelId)) {
            String lower = levelId.trim().toLowerCase(Locale.ROOT);
            for (String bad : BAD_LEVEL_PREFIXES) {
                if (lower.startsWith(bad)) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    protected Optional<UnifiedOffer> executeRealGetOffer(String externalId) {
        String cleanId = externalId.replace("SANDBOX-", "").trim();
        MercadoLivreAffiliateOfferRequest runtime = runtimeCuratedOffers.get(cleanId);
        if (runtime != null) {
            return Optional.of(buildCuratedOffer(runtime));
        }
        if (!hasOAuthCredentials()) {
            return Optional.empty();
        }
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        URI itemUri = UriComponentsBuilder.fromUriString(cfg.getApiUrl() + "/items")
                .queryParam("ids", cleanId)
                .build()
                .encode()
                .toUri();

        JsonNode arr = getAuthenticatedJson(itemUri, "/items");
        if (arr.isArray() && !arr.isEmpty()) {
            JsonNode wrapper = arr.get(0);
            if (wrapper.path("code").asInt(200) == 200 && wrapper.has("body")) {
                return Optional.of(normalize(wrapper.get("body"), DataSourceMode.REAL));
            }
        }
        return Optional.empty();
    }

    public UnifiedOffer buildCuratedOffer(MercadoLivreAffiliateOfferRequest req) {
        if (req == null) {
            throw new RegraDeNegocioException("Payload Mercado Livre obrigatório");
        }
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        String expectedTool = notBlank(cfg.getAffiliateTool()) ? cfg.getAffiliateTool().trim() : null;
        String expectedWord = notBlank(cfg.getAffiliateWord()) ? cfg.getAffiliateWord().trim() : null;

        String rawOrig = sanitizeExternalUrl(req.originalUrl());
        String rawAff = notBlank(req.affiliateUrl()) ? sanitizeExternalUrl(req.affiliateUrl()) : null;

        String urlAffiliate;
        String urlOriginal;
        if (rawAff != null) {
            if (!isValidMercadoLivreAffiliateUrl(rawAff, expectedTool, expectedWord)) {
                throw new RegraDeNegocioException(
                        "affiliateUrl do Mercado Livre inválida: informe link oficial meli.la / mercadolivre.com/sec/ ou URL com matt_tool e matt_word da conta");
            }
            urlAffiliate = rawAff;
            urlOriginal = rawOrig != null ? rawOrig : rawAff;
        } else if (rawOrig != null && isValidMercadoLivreProductUrl(rawOrig)) {
            urlOriginal = rawOrig;
            urlAffiliate = buildAffiliateUrl(rawOrig, null);
        } else {
            throw new RegraDeNegocioException(
                    "Informe affiliateUrl (meli.la / com rastreamento) ou originalUrl válida do Mercado Livre");
        }

        if (req.currentPrice() == null || req.currentPrice().signum() <= 0) {
            throw new RegraDeNegocioException("currentPrice deve ser maior que zero");
        }

        String externalId = notBlank(req.externalId())
                ? req.externalId().trim().toUpperCase(Locale.ROOT)
                : extractMlbId(urlOriginal)
                        .orElseGet(() -> "MLB-" + CryptoSigningUtils.sha256HexLower(urlAffiliate).substring(0, 10).toUpperCase(Locale.ROOT));

        String title = notBlank(req.title()) ? req.title().trim() : "Oferta Mercado Livre " + externalId;
        BigDecimal origPrice = (req.originalPrice() != null && req.originalPrice().compareTo(req.currentPrice()) > 0)
                ? req.originalPrice()
                : null;
        UnifiedOffer.Pricing pricing = normalizer.buildPricing(req.currentPrice(), origPrice, "BRL", null, null, false);

        String imageUrl = notBlank(req.imageUrl()) ? sanitizeExternalUrl(req.imageUrl()) : null;
        if (imageUrl != null && imageUrl.startsWith("http://")) {
            imageUrl = "https://" + imageUrl.substring(7);
        }

        boolean officialStore = Boolean.TRUE.equals(req.officialStore());
        boolean freeShipping = Boolean.TRUE.equals(req.freeShipping());
        boolean fullDelivery = Boolean.TRUE.equals(req.fullDelivery());
        int qty = req.availableQuantity() != null ? Math.max(0, req.availableQuantity()) : 1;
        boolean inStock = req.inStock() != null ? req.inStock() : qty > 0;

        String categorySlug = CategoryTaxonomy.resolve(req.category(), title, CategoryTaxonomy.OUTROS);
        UnifiedOffer.Rating rating = (req.averageStars() != null || req.reviewsCount() != null || req.soldCount() != null)
                ? new UnifiedOffer.Rating(req.averageStars(), req.reviewsCount(), req.soldCount())
                : null;

        Instant now = clock.instant();
        String contentHash = normalizer.computeContentHash(
                RetailerId.MERCADO_LIVRE, externalId, pricing.currentPrice(), null, inStock);

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.MERCADO_LIVRE,
                "MERCADO_LIVRE_AFFILIATE",
                DataSourceMode.REAL,
                externalId,
                null,
                deduplicator.computeCanonicalSku(null, title),
                title,
                urlOriginal,
                urlAffiliate,
                imageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(null, categorySlug),
                rating,
                new UnifiedOffer.Seller(
                        null,
                        notBlank(req.sellerName()) ? req.sellerName().trim() : "Mercado Livre Brasil",
                        officialStore,
                        officialStore ? "OFFICIAL_STORE" : "MERCADOLIDER"
                ),
                new UnifiedOffer.Shipping(
                        freeShipping,
                        freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                        fullDelivery ? "FULL" : "STANDARD"
                ),
                new UnifiedOffer.Stock(inStock, qty),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(12 * 3600L)),
                contentHash
        );
    }

    @Override
    public UnifiedOffer normalize(JsonNode rawItem, DataSourceMode mode) {
        String rawId = rawItem.path("id").asText("MLB0");
        String externalId = mode == DataSourceMode.SANDBOX && !rawId.startsWith("SANDBOX-")
                ? "SANDBOX-" + rawId
                : rawId;

        String title = rawItem.path("title").asText("Oferta Mercado Livre");
        String currency = rawItem.path("currency_id").asText("BRL");
        BigDecimal price = parseDecimalOrNull(rawItem.path("price").asText("0"));
        BigDecimal originalPrice = rawItem.hasNonNull("original_price")
                ? parseDecimalOrNull(rawItem.path("original_price").asText(null))
                : null;

        UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                price, originalPrice, currency, null, null, false);

        String ean = extractGtinFromAttributes(rawItem.path("attributes"));
        String permalink = sanitizeExternalUrl(rawItem.path("permalink")
                .asText("https://produto.mercadolivre.com.br/" + rawId));
        String urlAffiliate = mode == DataSourceMode.SANDBOX
                ? buildSandboxAffiliateUrl(permalink, defaultSubId(rawItem.path("category_id").asText(null)))
                : buildAffiliateUrl(permalink, defaultSubId(rawItem.path("category_id").asText(null)));

        String thumb = rawItem.path("thumbnail").asText(null);
        if (thumb != null) {
            thumb = thumb.replace("http://", "https://").replace("-I.jpg", "-O.jpg");
        }
        String imageUrl = sanitizeExternalUrl(thumb);

        boolean freeShipping = rawItem.path("shipping").path("free_shipping").asBoolean(false);
        String logisticType = rawItem.path("shipping").path("logistic_type").asText("STANDARD");
        boolean isOfficial = rawItem.hasNonNull("official_store_id");
        int availableQty = rawItem.path("available_quantity").asInt(1);
        boolean inStock = availableQty > 0 && !"paused".equalsIgnoreCase(rawItem.path("status").asText("active"));

        Instant now = clock.instant();
        String skuCanonical = deduplicator.computeCanonicalSku(ean, title);
        String contentHash = normalizer.computeContentHash(RetailerId.MERCADO_LIVRE, externalId, pricing.currentPrice(), null, inStock);

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.MERCADO_LIVRE,
                mode == DataSourceMode.SANDBOX ? "MERCADO_LIVRE_SANDBOX" : "MERCADO_LIVRE_API",
                mode,
                externalId,
                ean,
                skuCanonical,
                title,
                permalink,
                urlAffiliate,
                imageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(rawItem.path("category_id").asText(null),
                        CategoryTaxonomy.resolve(rawItem.path("domain_id").asText(""), title, CategoryTaxonomy.OUTROS)),
                new UnifiedOffer.Rating(null, null, rawItem.has("sold_quantity") ? rawItem.path("sold_quantity").asInt() : null),
                new UnifiedOffer.Seller(
                        rawItem.path("seller").path("id").asText(rawItem.path("seller_id").asText(null)),
                        rawItem.path("seller").path("nickname").asText("Vendedor Mercado Livre"),
                        isOfficial,
                        isOfficial ? "OFFICIAL_STORE" : "MERCADOLIDER"
                ),
                new UnifiedOffer.Shipping(
                        freeShipping,
                        freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                        "fulfillment".equalsIgnoreCase(logisticType) ? "FULL" : "STANDARD"
                ),
                new UnifiedOffer.Stock(inStock, availableQty),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(4 * 3600)),
                contentHash
        );
    }

    @Override
    public String buildAffiliateUrl(String originalUrl, String campaignSubId) {
        String clean = sanitizeExternalUrl(originalUrl);
        if (clean == null) {
            throw new RegraDeNegocioException("originalUrl é obrigatória para gerar link de afiliado");
        }
        if (isOfficialMeliShortLink(clean)) {
            return clean;
        }
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        if (!notBlank(cfg.getAffiliateTool()) || !notBlank(cfg.getAffiliateWord())) {
            throw new ConnectorConfigurationException(RetailerId.MERCADO_LIVRE,
                    "RETAILER_MERCADOLIVRE_AFFILIATE_TOOL e RETAILER_MERCADOLIVRE_AFFILIATE_WORD são obrigatórios para montar links com atribuição");
        }
        String tool = cfg.getAffiliateTool().trim();
        String word = cfg.getAffiliateWord().trim();
        String sep = clean.contains("?") ? "&" : "?";
        return clean + sep + "matt_tool=" + URLEncoder.encode(tool, StandardCharsets.UTF_8)
                + "&matt_word=" + URLEncoder.encode(word, StandardCharsets.UTF_8);
    }

    private String buildSandboxAffiliateUrl(String originalUrl, String campaignSubId) {
        String clean = sanitizeExternalUrl(originalUrl);
        if (hasAffiliateAttributionConfig()) {
            return buildAffiliateUrl(clean, campaignSubId);
        }
        String sep = clean.contains("?") ? "&" : "?";
        String word = notBlank(campaignSubId) ? campaignSubId : "sandbox";
        return clean + sep + "matt_tool=sandbox_tool&matt_word=" + URLEncoder.encode(word, StandardCharsets.UTF_8);
    }

    public Optional<UnifiedOffer> enforceAffiliateUrl(UnifiedOffer offer) {
        if (offer == null) {
            return Optional.empty();
        }
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        String expectedTool = notBlank(cfg.getAffiliateTool()) ? cfg.getAffiliateTool().trim() : null;
        String expectedWord = notBlank(cfg.getAffiliateWord()) ? cfg.getAffiliateWord().trim() : null;

        if (isValidMercadoLivreAffiliateUrl(offer.urlAffiliate(), expectedTool, expectedWord)) {
            return Optional.of(offer);
        }
        if (expectedTool == null || expectedWord == null || !isValidMercadoLivreProductUrl(offer.urlOriginal())) {
            return Optional.empty();
        }
        String rebuilt = buildAffiliateUrl(offer.urlOriginal(), null);
        if (!isValidMercadoLivreAffiliateUrl(rebuilt, expectedTool, expectedWord)) {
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

    public static boolean isOfficialMeliShortLink(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getHost() == null) {
                return false;
            }
            if (AbstractRetailerConnector.isBlockedSsrfHost(uri.getHost())) {
                return false;
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            if ("meli.la".equals(host)) {
                return SHORT_PATH.matcher(path).matches();
            }
            if ("mercadolivre.com".equals(host) || "www.mercadolivre.com".equals(host)) {
                return path.startsWith("/sec/") && path.length() > "/sec/".length();
            }
            return false;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static boolean isValidMercadoLivreProductUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getHost() == null) {
                return false;
            }
            if (AbstractRetailerConnector.isBlockedSsrfHost(uri.getHost())) {
                return false;
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            return host.equals("mercadolivre.com.br")
                    || host.equals("www.mercadolivre.com.br")
                    || host.equals("produto.mercadolivre.com.br")
                    || host.equals("oferta.mercadolivre.com.br");
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static boolean isValidMercadoLivreAffiliateUrl(String rawUrl, String expectedTool, String expectedWord) {
        if (isOfficialMeliShortLink(rawUrl)) {
            return true;
        }
        if (!isValidMercadoLivreProductUrl(rawUrl)) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            Map<String, String> params = parseQueryParams(uri.getRawQuery());
            String tool = params.get("matt_tool");
            String word = params.get("matt_word");
            if (tool == null || tool.isBlank() || word == null || word.isBlank()) {
                return false;
            }
            if ("afiliado_pendente".equalsIgnoreCase(tool.trim())) {
                return false;
            }
            if (expectedTool != null && !expectedTool.isBlank() && !expectedTool.trim().equals(tool.trim())) {
                return false;
            }
            if (expectedWord != null && !expectedWord.isBlank() && !expectedWord.trim().equals(word.trim())) {
                return false;
            }
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            map.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return map;
    }

    private JsonNode getAuthenticatedJson(URI uri, String routePath) {
        String token = ensureAccessToken(false);
        try {
            return executeGetWithToken(uri, token, routePath);
        } catch (HttpClientErrorException.Unauthorized unauthorized) {
            String refreshed = ensureAccessToken(true);
            try {
                return executeGetWithToken(uri, refreshed, routePath);
            } catch (HttpClientErrorException.Unauthorized stillUnauthorized) {
                throw new ConnectorExecutionException(RetailerId.MERCADO_LIVRE,
                        "Mercado Livre 401 Unauthorized na rota " + routePath + " mesmo após refresh OAuth2",
                        false, stillUnauthorized);
            }
        }
    }

    private JsonNode executeGetWithToken(URI uri, String token, String routePath) {
        try {
            String body = restClient.get()
                    .uri(uri)
                    .header("Authorization", "Bearer " + token)
                    .retrieve()
                    .body(String.class);
            return objectMapper.readTree(body == null ? "{}" : body);
        } catch (HttpClientErrorException.Forbidden forbidden) {
            throw new ConnectorExecutionException(RetailerId.MERCADO_LIVRE,
                    "Mercado Livre 403 Forbidden na rota " + routePath + ": verifique permissões do App/token OAuth2",
                    false, forbidden);
        } catch (RestClientResponseException e) {
            throw e;
        } catch (org.springframework.web.client.RestClientException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.MERCADO_LIVRE,
                    "Erro ao interpretar JSON do Mercado Livre: " + e.getMessage(), false, e);
        }
    }

    private synchronized String ensureAccessToken(boolean forceRefresh) {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        if (!forceRefresh && notBlank(activeAccessToken)) {
            return activeAccessToken;
        }
        if (!forceRefresh && notBlank(cfg.getAccessToken())) {
            activeAccessToken = cfg.getAccessToken();
            return activeAccessToken;
        }
        String refresh = notBlank(activeRefreshToken) ? activeRefreshToken : cfg.getRefreshToken();
        if (notBlank(cfg.getClientId()) && notBlank(cfg.getClientSecret()) && notBlank(refresh)) {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("grant_type", "refresh_token");
            form.add("client_id", cfg.getClientId());
            form.add("client_secret", cfg.getClientSecret());
            form.add("refresh_token", refresh);
            try {
                String resp = restClient.post()
                        .uri(cfg.getApiUrl() + "/oauth/token")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .body(form)
                        .retrieve()
                        .body(String.class);
                JsonNode node = objectMapper.readTree(resp == null ? "{}" : resp);
                String newToken = node.path("access_token").asText("");
                String rotatedRefresh = node.path("refresh_token").asText("");
                if (notBlank(rotatedRefresh)) {
                    activeRefreshToken = rotatedRefresh;
                }
                if (notBlank(newToken)) {
                    activeAccessToken = newToken;
                    return activeAccessToken;
                }
            } catch (Exception e) {
                throw new ConnectorExecutionException(RetailerId.MERCADO_LIVRE,
                        "Falha ao renovar OAuth token do Mercado Livre: " + e.getMessage(), false, e);
            }
        }
        throw new ConnectorConfigurationException(RetailerId.MERCADO_LIVRE,
                "Credenciais OAuth 2.0 do Mercado Livre indisponíveis (configure CLIENT_ID, CLIENT_SECRET e REFRESH_TOKEN)");
    }

    private static List<String> resolveSearchTerms(String keyword, IntegrationProperties.MercadoLivre cfg) {
        if (notBlank(keyword)) {
            return List.of(keyword.trim());
        }
        List<String> configured = parseCsv(cfg.getSearchTerms());
        return configured.isEmpty() ? List.of("ofertas") : configured;
    }

    private static List<String> parseCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String token : raw.split(",")) {
            if (!token.isBlank()) {
                out.add(token.trim());
            }
        }
        return out;
    }

    private static BigDecimal resolveMinDiscount(SearchCriteria criteria, IntegrationProperties.MercadoLivre cfg) {
        BigDecimal min = cfg.getMinDiscountPercentage() != null ? cfg.getMinDiscountPercentage() : new BigDecimal("10.0");
        if (criteria.minDiscountPercentage() != null && criteria.minDiscountPercentage().compareTo(min) > 0) {
            return criteria.minDiscountPercentage();
        }
        return min;
    }

    private String resolveRequestKey(MercadoLivreAffiliateOfferRequest req) {
        if (notBlank(req.externalId())) {
            return req.externalId().trim().toUpperCase(Locale.ROOT);
        }
        Optional<String> fromUrl = extractMlbId(req.originalUrl());
        if (fromUrl.isPresent()) {
            return fromUrl.get();
        }
        if (notBlank(req.affiliateUrl())) {
            return "MLB-" + CryptoSigningUtils.sha256HexLower(req.affiliateUrl().trim()).substring(0, 10).toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private static Optional<String> extractMlbId(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return Optional.empty();
        }
        Matcher m = MLB_ID_IN_URL.matcher(rawUrl);
        if (m.find()) {
            return Optional.of(m.group(1).replace("-", "").toUpperCase(Locale.ROOT));
        }
        return Optional.empty();
    }

    private String extractGtinFromAttributes(JsonNode attributes) {
        if (!attributes.isArray()) {
            return null;
        }
        for (JsonNode attr : attributes) {
            String id = attr.path("id").asText("");
            if ("GTIN".equalsIgnoreCase(id) || "EAN".equalsIgnoreCase(id)) {
                String val = attr.path("value_name").asText("");
                if (notBlank(val)) {
                    return val;
                }
            }
        }
        return null;
    }

    @Override
    protected List<UnifiedOffer> executeSandboxSearch(SearchCriteria criteria) {
        try {
            String sampleJson = """
                    [
                      {
                        "id": "MLB3918273645",
                        "title": "[SANDBOX] Smartphone Samsung Galaxy S24 256GB 5G Preto",
                        "price": 3399.00,
                        "original_price": 4499.00,
                        "currency_id": "BRL",
                        "available_quantity": 18,
                        "sold_quantity": 410,
                        "permalink": "https://produto.mercadolivre.com.br/MLB-3918273645-galaxy-s24",
                        "thumbnail": "https://http2.mlstatic.com/D_NQ_NP_391827-MLB-I.jpg",
                        "category_id": "MLB1055",
                        "official_store_id": 270,
                        "shipping": { "free_shipping": true, "logistic_type": "fulfillment" },
                        "seller": { "id": 99001, "nickname": "SAMSUNG_OFICIAL_MLB" },
                        "attributes": [ { "id": "GTIN", "value_name": "7891234567890" } ]
                      }
                    ]
                    """;
            JsonNode arr = objectMapper.readTree(sampleJson);
            String kw = criteria.keyword().toLowerCase(Locale.ROOT);
            List<UnifiedOffer> list = new ArrayList<>();
            for (JsonNode n : arr) {
                if (kw.isBlank() || n.path("title").asText("").toLowerCase(Locale.ROOT).contains(kw)) {
                    list.add(normalize(n, DataSourceMode.SANDBOX));
                }
            }
            return list;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.MERCADO_LIVRE, "Erro no sandbox Mercado Livre", false, e);
        }
    }

    @Override
    protected Optional<UnifiedOffer> executeSandboxGetOffer(String externalId) {
        String clean = externalId.replace("SANDBOX-", "");
        return executeSandboxSearch(new SearchCriteria("", null, null, null, Set.of(RetailerId.MERCADO_LIVRE), false, 1, 10))
                .stream()
                .filter(o -> o.externalId().endsWith(clean))
                .findFirst();
    }
}
