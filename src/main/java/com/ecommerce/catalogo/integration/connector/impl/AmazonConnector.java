package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.controller.dto.AmazonSiteStripeOfferRequest;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conector Oficial Amazon Brasil — Amazon Creators API (OAuth 2.0 Bearer Token,
 * substituta oficial da PA-API 5.0) com Rate Limiter estrito de 1 TPS padrão.
 * Documentação: https://affiliate-program.amazon.com/creatorsapi/docs/
 */
@Component
public class AmazonConnector extends AbstractRetailerConnector {

    public static final String DEFAULT_PARTNER_TAG = "achoupromo0f-20";
    private static final Pattern ASIN_IN_PATH = Pattern.compile("(?i)(?:/dp/|/gp/product/|/gp/aw/d/|/product/)([A-Z0-9]{10})");
    private static final Pattern RAW_ASIN = Pattern.compile("^[A-Za-z0-9]{10}$");
    private static final Set<String> ALLOWED_AMAZON_HOSTS = Set.of("amazon.com.br", "www.amazon.com.br", "amzn.to", "a.co");
    private static final List<Pattern> PRODUCT_IMAGE_PATTERNS = List.of(
            Pattern.compile("<meta[^>]*property=[\"']og:image[\"'][^>]*content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE),
            Pattern.compile("<meta[^>]*content=[\"']([^\"']+)[\"'][^>]*property=[\"']og:image[\"']", Pattern.CASE_INSENSITIVE),
            Pattern.compile("id=[\"']landingImage[\"'][^>]*data-old-hires=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\"hiRes\"\\s*:\\s*\"(https://[^\"]+)\""),
            Pattern.compile("\"large\"\\s*:\\s*\"(https://[^\"]+)\""),
            Pattern.compile("id=[\"']landingImage[\"'][^>]*src=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE)
    );
    private static final HttpClient IMAGE_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final Duration LIVE_SNAPSHOT_TTL = Duration.ofMinutes(25);
    private static final Duration LIVE_REFRESH_BUDGET = Duration.ofMillis(4500);
    private static final Pattern PRICE_TO_PAY_PATTERN = Pattern.compile(
            "priceToPay[\\s\\S]{0,600}?a-price-whole[^>]*>([0-9.]+)[<\\s\\S]{0,120}?a-price-fraction[^>]*>([0-9]{2})<",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern JSON_PRICE_AMOUNT_PATTERN = Pattern.compile(
            "\"priceAmount\"\\s*:\\s*([0-9]+(?:\\.[0-9]{1,2})?)");
    private static final Pattern BASIS_PRICE_PATTERN = Pattern.compile(
            "(?:basisPrice|a-text-price)[\\s\\S]{0,350}?R\\$(?:&nbsp;|\\s|\\u00A0)*([0-9]{1,3}(?:\\.[0-9]{3})*,[0-9]{2})",
            Pattern.CASE_INSENSITIVE);
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final BigDecimal MIN_VALID_DISCOUNT_PCT = new BigDecimal("15.00");
    private static final BigDecimal MAX_VALID_DISCOUNT_PCT = new BigDecimal("90.00");
    private static final BigDecimal MIN_LIVE_PRICE = new BigDecimal("10.00");

    public record LiveAmazonSnapshot(
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            String imageUrl,
            Instant fetchedAt
    ) {
    }

    private static final List<String> RESOURCES = List.of(
            "ItemInfo.Title",
            "ItemInfo.ExternalIds",
            "Images.Primary.Large",
            "Offers.Listings.Price",
            "Offers.Listings.SavingBasis",
            "Offers.Listings.Availability.Message",
            "Offers.Listings.DeliveryInfo.IsFreeShippingEligible"
    );

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private volatile String cachedAccessToken;
    private volatile Instant tokenExpiresAt = Instant.EPOCH;
    private volatile List<AmazonSiteStripeOfferRequest> cachedSiteStripeCatalog;
    private final Map<String, String> resolvedImageCache = new ConcurrentHashMap<>();
    private final Map<String, LiveAmazonSnapshot> liveSnapshotCache = new ConcurrentHashMap<>();

    public AmazonConnector(
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper
    ) {
        super(
                RetailerId.AMAZON,
                properties.getRetailers().getAmazon().isEnabled(),
                properties.getRetailers().getAmazon().isSandboxMode(),
                properties,
                resilienceExecutor,
                normalizer,
                deduplicator,
                clock
        );
        this.restClient = restClientBuilder.build();
        this.objectMapper = objectMapper;
    }

    @Override
    protected double getMaxTps() {
        return Math.max(0.5, properties.getRetailers().getAmazon().getMaxTps());
    }

    public boolean hasCreatorsApiCredentials() {
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        return notBlank(cfg.getCredentialId())
                && notBlank(cfg.getCredentialSecret())
                && notBlank(cfg.getPartnerTag());
    }

    public boolean hasSiteStripePartnerTag() {
        return notBlank(getEffectivePartnerTag());
    }

    @Override
    public boolean hasRealCredentials() {
        return hasCreatorsApiCredentials() || hasSiteStripePartnerTag();
    }

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        if (!hasCreatorsApiCredentials()) {
            return executeSiteStripeCatalogSearch(criteria);
        }
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("Keywords", criteria.keyword().isBlank() ? "ofertas" : criteria.keyword());
        payload.put("PartnerTag", cfg.getPartnerTag());
        payload.put("PartnerType", "Associates");
        payload.put("Marketplace", cfg.getMarketplace());
        payload.put("ItemPage", Math.min(10, criteria.page()));
        payload.put("ItemCount", Math.min(10, criteria.limit()));
        payload.put("Resources", RESOURCES);

        JsonNode root = postCreatorsApi("/searchItems", payload);
        JsonNode items = root.path("SearchResult").path("Items");
        if (!items.isArray()) {
            return List.of();
        }
        List<UnifiedOffer> offers = new ArrayList<>();
        for (JsonNode item : items) {
            offers.add(normalize(item, DataSourceMode.REAL));
        }
        return offers;
    }

    @Override
    protected Optional<UnifiedOffer> executeRealGetOffer(String externalId) {
        String cleanAsin = externalId.replace("SANDBOX-", "").trim().toUpperCase(Locale.ROOT);
        if (!hasCreatorsApiCredentials()) {
            return loadSiteStripeCatalog().stream()
                    .filter(item -> cleanAsin.equalsIgnoreCase(item.productUrlOrAsin()))
                    .map(this::buildSiteStripeOffer)
                    .findFirst();
        }
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ItemIds", List.of(cleanAsin));
        payload.put("PartnerTag", cfg.getPartnerTag());
        payload.put("PartnerType", "Associates");
        payload.put("Marketplace", cfg.getMarketplace());
        payload.put("Resources", RESOURCES);

        JsonNode root = postCreatorsApi("/getItems", payload);
        JsonNode items = root.path("ItemsResult").path("Items");
        if (items.isArray() && !items.isEmpty()) {
            return Optional.of(normalize(items.get(0), DataSourceMode.REAL));
        }
        return Optional.empty();
    }

    protected List<UnifiedOffer> executeSiteStripeCatalogSearch(SearchCriteria criteria) {
        String kw = normalizeKeyword(criteria.keyword());
        int limit = Math.max(1, Math.min(20, criteria.limit()));
        List<AmazonSiteStripeOfferRequest> matched = new ArrayList<>();
        for (AmazonSiteStripeOfferRequest item : loadSiteStripeCatalog()) {
            if (!kw.isEmpty()) {
                String haystack = normalizeKeyword(item.title() + " " + (item.category() == null ? "" : item.category()));
                if (!haystack.contains(kw)) {
                    continue;
                }
            }
            matched.add(item);
            if (matched.size() >= limit) {
                break;
            }
        }
        refreshLiveSnapshotsWithinBudget(matched);
        List<UnifiedOffer> results = new ArrayList<>(matched.size());
        for (AmazonSiteStripeOfferRequest item : matched) {
            results.add(buildSiteStripeOffer(item));
        }
        return results;
    }

    private void refreshLiveSnapshotsWithinBudget(List<AmazonSiteStripeOfferRequest> items) {
        Instant now = clock.instant();
        Instant deadline = now.plus(LIVE_REFRESH_BUDGET);
        List<AmazonSiteStripeOfferRequest> staleItems = items.stream()
                .filter(req -> {
                    Optional<String> asin = extractAsin(req.productUrlOrAsin());
                    if (asin.isEmpty()) {
                        return false;
                    }
                    LiveAmazonSnapshot snap = liveSnapshotCache.get(asin.get());
                    return snap == null || Duration.between(snap.fetchedAt(), now).compareTo(LIVE_SNAPSHOT_TTL) >= 0;
                })
                .limit(4)
                .toList();
        for (AmazonSiteStripeOfferRequest req : staleItems) {
            if (clock.instant().isAfter(deadline)) {
                break;
            }
            Optional<String> asin = extractAsin(req.productUrlOrAsin());
            if (asin.isEmpty()) {
                continue;
            }
            String canonicalUrl = "https://www.amazon.com.br/dp/" + asin.get();
            Optional<LiveAmazonSnapshot> fetched = fetchLiveSnapshot(canonicalUrl, clock.instant());
            fetched.ifPresent(snap -> liveSnapshotCache.put(asin.get(), snap));
        }
    }

    private List<AmazonSiteStripeOfferRequest> loadSiteStripeCatalog() {
        List<AmazonSiteStripeOfferRequest> cached = cachedSiteStripeCatalog;
        if (cached != null) {
            return cached;
        }
        try (InputStream in = new ClassPathResource("amazon-sitestripe-catalog.json").getInputStream()) {
            AmazonSiteStripeOfferRequest[] items = objectMapper.readValue(in, AmazonSiteStripeOfferRequest[].class);
            List<AmazonSiteStripeOfferRequest> loaded = items == null ? List.of() : List.of(items);
            cachedSiteStripeCatalog = loaded;
            return loaded;
        } catch (Exception ex) {
            throw new ConnectorExecutionException(RetailerId.AMAZON,
                    "Falha ao carregar catálogo Amazon SiteStripe: " + ex.getMessage(), false, ex);
        }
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
    public UnifiedOffer normalize(JsonNode rawItem, DataSourceMode mode) {
        String asin = rawItem.path("ASIN").asText("B000000000");
        String externalId = mode == DataSourceMode.SANDBOX && !asin.startsWith("SANDBOX-")
                ? "SANDBOX-" + asin
                : asin;

        String title = rawItem.path("ItemInfo").path("Title").path("DisplayValue").asText("Oferta Amazon");
        String ean = null;
        JsonNode eans = rawItem.path("ItemInfo").path("ExternalIds").path("EANs").path("DisplayValues");
        if (eans.isArray() && !eans.isEmpty()) {
            ean = eans.get(0).asText(null);
        }

        JsonNode listing = rawItem.path("Offers").path("Listings").isArray()
                && !rawItem.path("Offers").path("Listings").isEmpty()
                ? rawItem.path("Offers").path("Listings").get(0)
                : objectMapper.createObjectNode();

        String currency = listing.path("Price").path("Currency").asText("BRL");
        BigDecimal currentPrice = parseDecimalOrNull(listing.path("Price").path("Amount").asText("0"));
        BigDecimal savingBasis = listing.has("SavingBasis")
                ? parseDecimalOrNull(listing.path("SavingBasis").path("Amount").asText(null))
                : null;

        UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                currentPrice, savingBasis, currency, null, null, false);

        String detailUrl = sanitizeExternalUrl(rawItem.path("DetailPageURL")
                .asText("https://www.amazon.com.br/dp/" + asin));
        String urlAffiliate = detailUrl.contains("tag=")
                ? detailUrl
                : buildAffiliateUrl(detailUrl, defaultSubId(null));
        String imageUrl = sanitizeExternalUrl(
                rawItem.path("Images").path("Primary").path("Large").path("URL").asText(null));

        boolean freeShipping = listing.path("DeliveryInfo").path("IsFreeShippingEligible").asBoolean(false);
        String availabilityMsg = listing.path("Availability").path("Message").asText("Em estoque");
        boolean inStock = !availabilityMsg.toLowerCase(Locale.ROOT).contains("indispon");

        Instant now = clock.instant();
        String skuCanonical = deduplicator.computeCanonicalSku(ean, title);
        String contentHash = normalizer.computeContentHash(RetailerId.AMAZON, externalId, pricing.currentPrice(), null, inStock);

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.AMAZON,
                mode == DataSourceMode.SANDBOX ? "AMAZON_SANDBOX" : "AMAZON_CREATORS_API",
                mode,
                externalId,
                ean,
                skuCanonical,
                title,
                "https://www.amazon.com.br/dp/" + asin,
                urlAffiliate,
                imageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(null, "AMAZON_BR"),
                null,
                new UnifiedOffer.Seller("AMAZON_BR", "Amazon.com.br", true, "PRIME"),
                new UnifiedOffer.Shipping(
                        freeShipping,
                        freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                        "FBA_PRIME"
                ),
                new UnifiedOffer.Stock(inStock, null),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(4 * 3600)),
                contentHash
        );
    }

    public String getEffectivePartnerTag() {
        String configured = properties.getRetailers().getAmazon().getPartnerTag();
        return notBlank(configured) ? configured.trim() : DEFAULT_PARTNER_TAG;
    }

    public Optional<String> extractAsin(String urlOrAsin) {
        if (!notBlank(urlOrAsin)) {
            return Optional.empty();
        }
        String trimmed = urlOrAsin.trim();
        if (RAW_ASIN.matcher(trimmed).matches() && trimmed.chars().anyMatch(Character::isDigit)) {
            return Optional.of(trimmed.toUpperCase(Locale.ROOT));
        }
        Matcher m = ASIN_IN_PATH.matcher(trimmed);
        if (m.find()) {
            return Optional.of(m.group(1).toUpperCase(Locale.ROOT));
        }
        return Optional.empty();
    }

    public String buildSiteStripeSearchUrl(String keyword) {
        String siteStripeParams = buildSiteStripeQueryParams();
        if (!notBlank(keyword)) {
            return "https://www.amazon.com.br/gp/goldbox?" + siteStripeParams;
        }
        String trimmed = keyword.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return buildAffiliateUrl(validateAmazonDomainUrl(trimmed), null);
        }
        Optional<String> asin = extractAsin(trimmed);
        if (asin.isPresent()) {
            return "https://www.amazon.com.br/dp/" + asin.get() + "?" + siteStripeParams;
        }
        return "https://www.amazon.com.br/s?k="
                + URLEncoder.encode(trimmed, StandardCharsets.UTF_8)
                + "&" + siteStripeParams;
    }

    public String buildSiteStripeDealsUrl() {
        return "https://www.amazon.com.br/gp/goldbox?" + buildSiteStripeQueryParams();
    }

    public String buildSiteStripeBestSellersUrl() {
        return "https://www.amazon.com.br/gp/bestsellers?" + buildSiteStripeQueryParams();
    }

    public UnifiedOffer buildSiteStripeOffer(AmazonSiteStripeOfferRequest req) {
        if (req == null) {
            throw new RegraDeNegocioException("Payload Amazon SiteStripe obrigatório");
        }
        String input = req.productUrlOrAsin().trim();
        Optional<String> extractedAsin = extractAsin(input);

        String canonicalUrl;
        if (extractedAsin.isPresent() && RAW_ASIN.matcher(input).matches()) {
            canonicalUrl = "https://www.amazon.com.br/dp/" + extractedAsin.get();
        } else {
            String safeInputUrl = validateAmazonDomainUrl(input);
            canonicalUrl = extractedAsin.map(a -> "https://www.amazon.com.br/dp/" + a).orElse(safeInputUrl);
        }

        String urlAffiliate;
        if (notBlank(req.affiliateUrl())) {
            urlAffiliate = buildAffiliateUrl(validateAmazonDomainUrl(req.affiliateUrl()), null);
        } else {
            urlAffiliate = buildAffiliateUrl(canonicalUrl, null);
        }

        String externalId = extractedAsin.orElseGet(() ->
                "AMZ-" + CryptoSigningUtils.sha256HexLower(canonicalUrl).substring(0, 10).toUpperCase(Locale.ROOT));

        String cleanImageUrl = sanitizeExternalUrl(req.imageUrl());
        BigDecimal effectiveCurrentPrice = req.currentPrice();
        BigDecimal effectiveOriginalPrice = req.originalPrice();

        LiveAmazonSnapshot live = liveSnapshotCache.get(externalId);
        if (live != null && live.fetchedAt() != null
                && Duration.between(live.fetchedAt(), clock.instant()).compareTo(LIVE_SNAPSHOT_TTL) < 0) {
            if (cleanImageUrl == null && live.imageUrl() != null) {
                cleanImageUrl = live.imageUrl();
            }
            if (live.currentPrice() != null && live.currentPrice().compareTo(MIN_LIVE_PRICE) >= 0) {
                BigDecimal candidateOriginal = (live.originalPrice() != null && live.originalPrice().compareTo(live.currentPrice()) > 0)
                        ? live.originalPrice()
                        : effectiveOriginalPrice;
                if (candidateOriginal != null && candidateOriginal.compareTo(live.currentPrice()) > 0) {
                    BigDecimal pct = candidateOriginal.subtract(live.currentPrice())
                            .multiply(ONE_HUNDRED)
                            .divide(candidateOriginal, 2, RoundingMode.HALF_UP);
                    if (pct.compareTo(MIN_VALID_DISCOUNT_PCT) >= 0 && pct.compareTo(MAX_VALID_DISCOUNT_PCT) <= 0) {
                        effectiveCurrentPrice = live.currentPrice();
                        effectiveOriginalPrice = candidateOriginal;
                    }
                }
            }
        }

        if (cleanImageUrl == null && canonicalUrl.startsWith("https://www.amazon.com.br/")) {
            cleanImageUrl = resolveOrFetchProductImageUrl(externalId, canonicalUrl);
        }
        UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                effectiveCurrentPrice, effectiveOriginalPrice, "BRL", null, null, false);

        boolean official = req.officialStore() == null || req.officialStore();
        boolean freeShipping = req.freeShipping() == null || req.freeShipping();
        String categoryName = notBlank(req.category()) ? req.category().trim() : "AMAZON_BR";

        UnifiedOffer.Rating rating = (req.rating() != null || req.reviewsCount() != null)
                ? new UnifiedOffer.Rating(req.rating(), req.reviewsCount(), null)
                : null;

        Instant now = clock.instant();
        String cleanTitle = req.title().trim();
        String skuCanonical = deduplicator.computeCanonicalSku(null, cleanTitle);
        String contentHash = normalizer.computeContentHash(RetailerId.AMAZON, externalId, pricing.currentPrice(), null, true);

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.AMAZON,
                "AMAZON_SITESTRIPE",
                DataSourceMode.REAL,
                externalId,
                null,
                skuCanonical,
                cleanTitle,
                canonicalUrl,
                urlAffiliate,
                cleanImageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(null, categoryName),
                rating,
                new UnifiedOffer.Seller("AMAZON_BR", "Amazon.com.br", official, "PRIME"),
                new UnifiedOffer.Shipping(
                        freeShipping,
                        freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                        "FBA_PRIME"
                ),
                new UnifiedOffer.Stock(true, null),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(24 * 3600L)),
                contentHash
        );
    }

    private String resolveOrFetchProductImageUrl(String cacheKey, String canonicalUrl) {
        String cached = resolvedImageCache.get(cacheKey);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String fetched = fetchAmazonListingImageUrl(canonicalUrl);
        resolvedImageCache.put(cacheKey, fetched == null ? "" : fetched);
        return fetched;
    }

    /**
     * Lê a foto principal pública de um anúncio amazon.com.br caso o cadastro SiteStripe
     * não tenha enviado imageUrl; aborta imediatamente se detectar CAPTCHA/anti-bot.
     */
    protected String fetchAmazonListingImageUrl(String canonicalUrl) {
        return fetchLiveSnapshot(canonicalUrl, clock.instant())
                .map(LiveAmazonSnapshot::imageUrl)
                .orElse(null);
    }

    /**
     * Consulta pura por HTTP no servidor (sem Chrome) para atualizar preço e foto oficial
     * de um anúncio amazon.com.br; aborta imediatamente se detectar gate anti-bot/CAPTCHA.
     */
    protected Optional<LiveAmazonSnapshot> fetchLiveSnapshot(String canonicalUrl, Instant fetchedAt) {
        try {
            String safeUrl = validateAmazonDomainUrl(canonicalUrl);
            String host = URI.create(safeUrl).getHost();
            if (host == null || !host.toLowerCase(Locale.ROOT).endsWith("amazon.com.br")) {
                return Optional.empty();
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(safeUrl))
                    .timeout(Duration.ofMillis(2500))
                    .header("User-Agent", "Mozilla/5.0 (compatible; AchoCatalogoBot/1.0)")
                    .header("Accept-Language", "pt-BR,pt;q=0.9")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = IMAGE_HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            try (InputStream body = response.body()) {
                byte[] chunk = body.readNBytes(393_216);
                String html = new String(chunk, StandardCharsets.UTF_8);
                return extractLiveSnapshotFromHtml(html, fetchedAt);
            }
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    public static Optional<LiveAmazonSnapshot> extractLiveSnapshotFromHtml(String html) {
        return extractLiveSnapshotFromHtml(html, Instant.now());
    }

    public static Optional<LiveAmazonSnapshot> extractLiveSnapshotFromHtml(String html, Instant fetchedAt) {
        if (html == null || html.isBlank() || containsAntiBotGate(html)) {
            return Optional.empty();
        }
        String imageUrl = extractProductImageFromHtml(html);
        BigDecimal currentPrice = extractPriceToPayBrl(html);
        BigDecimal originalPrice = extractBasisPriceBrl(html);
        if (originalPrice != null && (currentPrice == null || originalPrice.compareTo(currentPrice) <= 0)) {
            originalPrice = null;
        }
        if (imageUrl == null && currentPrice == null) {
            return Optional.empty();
        }
        return Optional.of(new LiveAmazonSnapshot(currentPrice, originalPrice, imageUrl, fetchedAt));
    }

    private static boolean containsAntiBotGate(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        return lower.contains("validatecaptcha")
                || lower.contains("robot check")
                || lower.contains("api-services-support@amazon")
                || lower.contains("type the characters you see");
    }

    private static BigDecimal extractPriceToPayBrl(String html) {
        Matcher m = PRICE_TO_PAY_PATTERN.matcher(html);
        if (m.find()) {
            BigDecimal val = parseDecimalOrNull(m.group(1) + "," + m.group(2));
            if (val != null && val.compareTo(MIN_LIVE_PRICE) >= 0) {
                return val;
            }
        }
        Matcher json = JSON_PRICE_AMOUNT_PATTERN.matcher(html);
        if (json.find()) {
            BigDecimal val = parseDecimalOrNull(json.group(1));
            if (val != null && val.compareTo(MIN_LIVE_PRICE) >= 0) {
                return val;
            }
        }
        return null;
    }

    private static BigDecimal extractBasisPriceBrl(String html) {
        Matcher m = BASIS_PRICE_PATTERN.matcher(html);
        if (m.find()) {
            BigDecimal val = parseDecimalOrNull(m.group(1));
            if (val != null && val.compareTo(MIN_LIVE_PRICE) >= 0) {
                return val;
            }
        }
        return null;
    }

    public static String extractProductImageFromHtml(String html) {
        if (html == null || html.isBlank() || containsAntiBotGate(html)) {
            return null;
        }
        for (Pattern pattern : PRODUCT_IMAGE_PATTERNS) {
            Matcher m = pattern.matcher(html);
            if (m.find()) {
                String candidate = m.group(1).trim().replace("&amp;", "&");
                if (isSafeAmazonImageUrl(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static boolean isSafeAmazonImageUrl(String rawUrl) {
        if (!notBlank(rawUrl)) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme) || host == null || uri.getRawUserInfo() != null) {
                return false;
            }
            String normalizedHost = host.toLowerCase(Locale.ROOT);
            return normalizedHost.endsWith(".media-amazon.com") || normalizedHost.endsWith(".ssl-images-amazon.com");
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private String validateAmazonDomainUrl(String rawUrl) {
        String clean = sanitizeExternalUrl(rawUrl);
        if (clean == null) {
            throw new RegraDeNegocioException("URL da Amazon é obrigatória");
        }
        String host = URI.create(clean).getHost();
        String normalizedHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (!ALLOWED_AMAZON_HOSTS.contains(normalizedHost)) {
            throw new RegraDeNegocioException("Somente URLs oficiais da Amazon (amazon.com.br ou amzn.to) são aceitas");
        }
        return clean;
    }

    private String buildSiteStripeQueryParams() {
        String encodedTag = URLEncoder.encode(getEffectivePartnerTag(), StandardCharsets.UTF_8);
        return "tag=" + encodedTag + "&linkCode=ll1&language=pt_BR";
    }

    @Override
    public String buildAffiliateUrl(String originalUrl, String campaignSubId) {
        String clean = sanitizeExternalUrl(originalUrl);
        if (clean == null) {
            throw new RegraDeNegocioException("originalUrl é obrigatória para gerar link de afiliado");
        }
        String host = URI.create(clean).getHost();
        if (host != null && "amzn.to".equalsIgnoreCase(host)) {
            return clean;
        }
        Optional<String> asin = extractAsin(clean);
        if (asin.isPresent() && host != null && host.toLowerCase(Locale.ROOT).endsWith("amazon.com.br")) {
            return "https://www.amazon.com.br/dp/" + asin.get() + "?" + buildSiteStripeQueryParams();
        }
        String encodedTag = URLEncoder.encode(getEffectivePartnerTag(), StandardCharsets.UTF_8);
        String out = clean;
        if (out.matches(".*[?&]tag=[^&#]*.*")) {
            out = out.replaceFirst("([?&])tag=[^&#]*", "$1tag=" + encodedTag);
        } else {
            out = out + (out.contains("?") ? "&" : "?") + "tag=" + encodedTag;
        }
        if (!out.matches(".*[?&]linkCode=[^&#]*.*")) {
            out = out + "&linkCode=ll1";
        }
        if (!out.matches(".*[?&]language=[^&#]*.*")) {
            out = out + "&language=pt_BR";
        }
        return out;
    }

    private JsonNode postCreatorsApi(String path, Map<String, Object> payload) {
        try {
            IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
            String token = obtainOAuthBearerToken();
            String jsonBody = objectMapper.writeValueAsString(payload);

            String response = restClient.post()
                    .uri(cfg.getApiUrl() + path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Amz-Marketplace", cfg.getMarketplace())
                    .body(jsonBody)
                    .retrieve()
                    .body(String.class);

            JsonNode root = objectMapper.readTree(response == null ? "{}" : response);
            if (root.has("Errors") && root.get("Errors").isArray() && !root.get("Errors").isEmpty()) {
                String msg = root.get("Errors").get(0).path("Message").asText("Erro Creators API Amazon");
                throw new ConnectorExecutionException(RetailerId.AMAZON, "Amazon API erro: " + msg, false);
            }
            return root;
        } catch (ConnectorExecutionException e) {
            throw e;
        } catch (org.springframework.web.client.RestClientException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.AMAZON,
                    "Erro ao processar resposta Amazon Creators API: " + e.getMessage(), false, e);
        }
    }

    private synchronized String obtainOAuthBearerToken() {
        Instant now = clock.instant();
        if (notBlank(cachedAccessToken) && now.isBefore(tokenExpiresAt.minusSeconds(30))) {
            return cachedAccessToken;
        }
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", cfg.getCredentialId());
        form.add("client_secret", cfg.getCredentialSecret());
        form.add("scope", "creatorsapi/default");

        try {
            String resp = restClient.post()
                    .uri(cfg.getTokenUrl())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(String.class);
            JsonNode node = objectMapper.readTree(resp == null ? "{}" : resp);
            String token = node.path("access_token").asText("");
            long expiresIn = node.path("expires_in").asLong(3600L);
            if (!notBlank(token)) {
                throw new ConnectorExecutionException(RetailerId.AMAZON, "Token OAuth2 vazio retornado pela Amazon", false);
            }
            cachedAccessToken = token;
            tokenExpiresAt = now.plusSeconds(expiresIn);
            return cachedAccessToken;
        } catch (org.springframework.web.client.RestClientException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.AMAZON,
                    "Falha na autenticação OAuth2 Amazon Creators API: " + e.getMessage(), false, e);
        }
    }

    @Override
    protected List<UnifiedOffer> executeSandboxSearch(SearchCriteria criteria) {
        try {
            String sampleJson = """
                    [
                      {
                        "ASIN": "B0CS5XYZ99",
                        "DetailPageURL": "https://www.amazon.com.br/dp/B0CS5XYZ99?tag=sandbox-20",
                        "ItemInfo": {
                          "Title": { "DisplayValue": "[SANDBOX] Smartphone Samsung Galaxy S24 256GB 5G Preto" },
                          "ExternalIds": { "EANs": { "DisplayValues": [ "7891234567890" ] } }
                        },
                        "Images": { "Primary": { "Large": { "URL": "https://m.media-amazon.com/images/I/sandbox-s24.jpg" } } },
                        "Offers": {
                          "Listings": [
                            {
                              "Price": { "Amount": 3299.00, "Currency": "BRL" },
                              "SavingBasis": { "Amount": 4499.00 },
                              "Availability": { "Message": "Em estoque" },
                              "DeliveryInfo": { "IsFreeShippingEligible": true }
                            }
                          ]
                        }
                      }
                    ]
                    """;
            JsonNode arr = objectMapper.readTree(sampleJson);
            String kw = criteria.keyword().toLowerCase(Locale.ROOT);
            List<UnifiedOffer> list = new ArrayList<>();
            for (JsonNode n : arr) {
                String title = n.path("ItemInfo").path("Title").path("DisplayValue").asText("").toLowerCase(Locale.ROOT);
                if (kw.isBlank() || title.contains(kw)) {
                    list.add(normalize(n, DataSourceMode.SANDBOX));
                }
            }
            return list;
        } catch (Exception e) {
            throw new ConnectorExecutionException(RetailerId.AMAZON, "Erro no sandbox Amazon", false, e);
        }
    }

    @Override
    protected Optional<UnifiedOffer> executeSandboxGetOffer(String externalId) {
        String clean = externalId.replace("SANDBOX-", "");
        return executeSandboxSearch(new SearchCriteria("", null, null, null, Set.of(RetailerId.AMAZON), false, 1, 10))
                .stream()
                .filter(o -> o.externalId().endsWith(clean))
                .findFirst();
    }
}

