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

import java.io.ByteArrayInputStream;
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
import java.util.zip.GZIPInputStream;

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
    private static final BigDecimal MIN_PUBLIC_SEARCH_PRICE = new BigDecimal("20.00");
    private static final BigDecimal MIN_PUBLIC_SEARCH_RATING = new BigDecimal("4.2");
    private static final int MIN_PUBLIC_SEARCH_REVIEWS = 5;
    private static final Pattern SEARCH_RESULT_ASIN_PATTERN = Pattern.compile("data-asin=\"(B0[A-Z0-9]{8})\"");
    private static final Pattern SEARCH_H2_PATTERN = Pattern.compile("(?is)<h2[^>]*>([\\s\\S]*?)</h2>");
    private static final Pattern SEARCH_IMG_SRC_PATTERN = Pattern.compile(
            "(?is)class=\"[^\"]*s-image[^\"]*\"[^>]*src=\"(https://m\\.media-amazon\\.com/images/I/[^\"]+)\"");
    private static final Pattern SEARCH_IMG_ALT_PATTERN = Pattern.compile(
            "(?is)class=\"[^\"]*s-image[^\"]*\"[^>]*alt=\"([^\"]+)\"");
    private static final Pattern SEARCH_CARD_PRICE_PATTERN = Pattern.compile(
            "(?is)class=\"a-price\"[^>]*>[\\s\\S]{0,220}?a-price-whole\">([0-9.]+)<[\\s\\S]{0,120}?a-price-fraction\">([0-9]{2})<");
    private static final Pattern SEARCH_CARD_PRICE_FALLBACK_PATTERN = Pattern.compile(
            "(?is)a-price-whole\">([0-9.]+)<[\\s\\S]{0,120}?a-price-fraction\">([0-9]{2})<");
    private static final Pattern SEARCH_CARD_STRIKE_BASIS_PATTERN = Pattern.compile(
            "(?is)a-text-price[^>]*data-a-strike=\"true\"[^>]*><span[^>]*class=\"a-offscreen\"[^>]*>R\\$(?:&nbsp;|\\s|\\u00A0)*([0-9]{1,3}(?:\\.[0-9]{3})*,[0-9]{2})<");
    private static final Pattern SEARCH_CARD_TEXT_BASIS_PATTERN = Pattern.compile(
            "(?is)a-text-price[^>]*><span[^>]*class=\"a-offscreen\"[^>]*>R\\$(?:&nbsp;|\\s|\\u00A0)*([0-9]{1,3}(?:\\.[0-9]{3})*,[0-9]{2})<");
    private static final Pattern SEARCH_CARD_RATING_PATTERN = Pattern.compile(
            "(?is)([0-5],[0-9])\\s+de\\s+5\\s+estrelas");
    private static final Pattern SEARCH_CARD_REVIEWS_PATTERN = Pattern.compile(
            "(?is)aria-label=\"([0-9.]+)\\s+classifica");
    private static final Pattern NUMERIC_HEX_ENTITY_PATTERN = Pattern.compile("(?i)&#x([0-9a-f]+);");
    private static final Pattern NUMERIC_DEC_ENTITY_PATTERN = Pattern.compile("&#(\\d+);");
    private static final Pattern HTML_PROMO_CODE_PATTERN = Pattern.compile(
            "(?i)(?:c[oó]digo\\s+promocional|use\\s+o\\s+cupom|cupom)\\s*[:\\-]?\\s*([A-Z0-9]{4,20})\\b");
    private static final Pattern HTML_VPC_COUPON_PATTERN = Pattern.compile(
            "(?i)(?:vpcButton|promoMessageCXCW|couponBadge|couponLabelText)[\\s\\S]{0,400}?(?:aplicar\\s+cupom|cupom|economize)([\\s\\S]{0,160})");
    private static final Pattern PERCENT_DISCOUNT_PATTERN = Pattern.compile("(\\d+(?:[.,]\\d{1,2})?)\\s*%");
    private static final Pattern FIXED_BRL_DISCOUNT_PATTERN = Pattern.compile("R\\$\\s*(\\d+(?:\\.\\d{3})*(?:,\\d{1,2})?)");
    private static final Set<String> IGNORED_COUPON_TOKENS = Set.of(
            "PARA", "EXCLUSIVO", "EXCLUSIVA", "AMAZON", "PRIME", "DESCONTO", "APLICAR",
            "OFERTA", "VALIDO", "AQUI", "HOJE", "NAO", "COM", "POR", "SEU", "SUA"
    );

    public record LiveAmazonSnapshot(
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            String imageUrl,
            Instant fetchedAt,
            UnifiedOffer.Coupon coupon
    ) {
        public LiveAmazonSnapshot(
                BigDecimal currentPrice,
                BigDecimal originalPrice,
                String imageUrl,
                Instant fetchedAt
        ) {
            this(currentPrice, originalPrice, imageUrl, fetchedAt, null);
        }
    }

    private static final List<String> RESOURCES = List.of(
            "ItemInfo.Title",
            "ItemInfo.Classifications",
            "ItemInfo.ExternalIds",
            "Images.Primary.Large",
            "Offers.Listings.Price",
            "Offers.Listings.SavingBasis",
            "Offers.Listings.Promotions",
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
        int targetLimit = Math.max(1, Math.min(50, criteria.limit()));
        int startPage = Math.max(1, Math.min(10, criteria.page()));
        int maxPages = Math.min(5, (targetLimit + 9) / 10);

        List<UnifiedOffer> offers = new ArrayList<>();
        for (int p = 0; p < maxPages && offers.size() < targetLimit; p++) {
            int currentPage = startPage + p;
            if (currentPage > 10) {
                break;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("Keywords", criteria.keyword().isBlank() ? "ofertas" : criteria.keyword());
            payload.put("PartnerTag", cfg.getPartnerTag());
            payload.put("PartnerType", "Associates");
            payload.put("Marketplace", cfg.getMarketplace());
            payload.put("ItemPage", currentPage);
            payload.put("ItemCount", Math.min(10, targetLimit - offers.size()));
            payload.put("Resources", RESOURCES);

            JsonNode root = postCreatorsApi("/searchItems", payload);
            JsonNode items = root.path("SearchResult").path("Items");
            if (!items.isArray() || items.isEmpty()) {
                break;
            }
            for (JsonNode item : items) {
                offers.add(normalize(item, DataSourceMode.REAL));
            }
            if (items.size() < 10) {
                break;
            }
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
        int limit = Math.max(1, Math.min(50, criteria.limit()));
        int page = Math.max(1, Math.min(10, criteria.page()));
        String rawKeyword = criteria.keyword() == null ? "" : criteria.keyword();
        String normalizedQuery = normalizeSearchQuery(rawKeyword);
        Map<String, UnifiedOffer> merged = new LinkedHashMap<>();

        if (!normalizedQuery.isEmpty()) {
            for (UnifiedOffer liveOffer : searchPublicSiteStripe(normalizedQuery, limit, page)) {
                merged.putIfAbsent(liveOffer.externalId(), liveOffer);
                if (merged.size() >= limit) {
                    return List.copyOf(merged.values());
                }
            }
            List<AmazonSiteStripeOfferRequest> matched = new ArrayList<>();
            for (AmazonSiteStripeOfferRequest item : loadSiteStripeCatalog()) {
                if (matchesSiteStripeCatalogItem(item, normalizedQuery)) {
                    matched.add(item);
                }
            }
            refreshLiveSnapshotsWithinBudget(matched);
            for (AmazonSiteStripeOfferRequest item : matched) {
                UnifiedOffer offer = buildSiteStripeOffer(item);
                merged.putIfAbsent(offer.externalId(), offer);
                if (merged.size() >= limit) {
                    break;
                }
            }
            return List.copyOf(merged.values());
        }

        for (UnifiedOffer liveOffer : searchPublicSiteStripe("ofertas", Math.min(limit, 25))) {
            merged.putIfAbsent(liveOffer.externalId(), liveOffer);
            if (merged.size() >= limit) {
                return List.copyOf(merged.values());
            }
        }
        List<AmazonSiteStripeOfferRequest> catalog = loadSiteStripeCatalog();
        int remaining = limit - merged.size();
        List<AmazonSiteStripeOfferRequest> slice = catalog.subList(0, Math.min(remaining, catalog.size()));
        refreshLiveSnapshotsWithinBudget(slice);
        for (AmazonSiteStripeOfferRequest item : slice) {
            UnifiedOffer offer = buildSiteStripeOffer(item);
            merged.putIfAbsent(offer.externalId(), offer);
            if (merged.size() >= limit) {
                break;
            }
        }
        return List.copyOf(merged.values());
    }

    protected List<UnifiedOffer> searchPublicSiteStripe(String query, int maxItems) {
        return searchPublicSiteStripe(query, maxItems, 1);
    }

    /**
     * Consulta pública controlada em amazon.com.br/s?k=... (gzip, 4s timeout),
     * abortando imediatamente em CAPTCHA/anti-bot sem tentar burlar proteção.
     */
    protected List<UnifiedOffer> searchPublicSiteStripe(String query, int maxItems, int page) {
        if (!notBlank(query) || maxItems <= 0) {
            return List.of();
        }
        try {
            int safePage = Math.max(1, Math.min(10, page));
            String searchUrl = "https://www.amazon.com.br/s?k="
                    + URLEncoder.encode(query.trim(), StandardCharsets.UTF_8)
                    + (safePage > 1 ? "&page=" + safePage : "");
            HttpRequest request = HttpRequest.newBuilder(URI.create(searchUrl))
                    .timeout(Duration.ofMillis(4000))
                    .header("User-Agent", "Mozilla/5.0 (compatible; AchoCatalogoBot/1.0)")
                    .header("Accept-Language", "pt-BR,pt;q=0.9")
                    .header("Accept-Encoding", "gzip")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = IMAGE_HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                return List.of();
            }
            String html = readHttpHtmlBody(response, 1_048_576);
            List<UnifiedOffer> parsed = parsePublicSearchResults(html, clock.instant());
            if (parsed.size() > maxItems) {
                return parsed.subList(0, maxItems);
            }
            return parsed;
        } catch (Exception ex) {
            return List.of();
        }
    }

    public List<UnifiedOffer> parsePublicSearchResults(String html, Instant fetchedAt) {
        if (html == null || html.isBlank() || containsAntiBotGate(html)) {
            return List.of();
        }
        String[] parts = html.split("data-component-type=\"s-search-result\"");
        if (parts.length <= 1) {
            return List.of();
        }
        Instant now = fetchedAt != null ? fetchedAt : clock.instant();
        Instant expiresAt = now.plusSeconds(24 * 3600L);
        List<UnifiedOffer> out = new ArrayList<>();
        Set<String> seenAsins = new HashSet<>();

        for (int i = 1; i < parts.length; i++) {
            String prev = parts[i - 1];
            String card = parts[i];
            int nextSplit = card.indexOf("data-component-type=\"s-search-result\"");
            if (nextSplit > 0) {
                card = card.substring(0, nextSplit);
            }

            String asin = extractLastAsin(prev);
            if (asin == null || !seenAsins.add(asin)) {
                continue;
            }

            String title = extractSearchCardTitle(card);
            if (title == null || title.length() < 8 || title.endsWith("...")) {
                continue;
            }

            String imageUrl = extractSearchCardImage(card);
            if (imageUrl == null) {
                continue;
            }

            BigDecimal currentPrice = extractSearchCardCurrentPrice(card);
            BigDecimal originalPrice = extractSearchCardBasisPrice(card);
            if (currentPrice == null || originalPrice == null
                    || currentPrice.compareTo(MIN_PUBLIC_SEARCH_PRICE) < 0
                    || originalPrice.compareTo(currentPrice) <= 0) {
                continue;
            }
            BigDecimal discountPct = originalPrice.subtract(currentPrice)
                    .multiply(ONE_HUNDRED)
                    .divide(originalPrice, 2, RoundingMode.HALF_UP);
            if (discountPct.compareTo(MIN_VALID_DISCOUNT_PCT) < 0 || discountPct.compareTo(MAX_VALID_DISCOUNT_PCT) > 0) {
                continue;
            }

            BigDecimal ratingVal = extractSearchCardRating(card);
            Integer reviewsVal = extractSearchCardReviews(card);
            if (ratingVal == null || ratingVal.compareTo(MIN_PUBLIC_SEARCH_RATING) < 0
                    || reviewsVal == null || reviewsVal < MIN_PUBLIC_SEARCH_REVIEWS) {
                continue;
            }

            String canonicalUrl = "https://www.amazon.com.br/dp/" + asin;
            String urlAffiliate = buildAffiliateUrl(canonicalUrl, null);
            UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                    currentPrice, originalPrice, "BRL", null, null, false);
            UnifiedOffer.Coupon coupon = extractCouponFromHtml(card, expiresAt);
            String category = CategoryTaxonomy.resolve(null, title, CategoryTaxonomy.OUTROS);
            String lowerCard = card.toLowerCase(Locale.ROOT);
            boolean freeShipping = lowerCard.contains("entrega grátis")
                    || lowerCard.contains("entrega gratis")
                    || lowerCard.contains("frete grátis")
                    || lowerCard.contains("frete gratis")
                    || lowerCard.contains("a-icon-prime");
            String skuCanonical = deduplicator.computeCanonicalSku(null, title);
            String contentHash = normalizer.computeContentHash(
                    RetailerId.AMAZON, asin, pricing.currentPrice(),
                    coupon != null ? coupon.code() : null, true);

            out.add(new UnifiedOffer(
                    UUID.randomUUID().toString(),
                    RetailerId.AMAZON,
                    "AMAZON_SITESTRIPE",
                    DataSourceMode.REAL,
                    asin,
                    null,
                    skuCanonical,
                    title,
                    canonicalUrl,
                    urlAffiliate,
                    imageUrl,
                    pricing,
                    coupon,
                    new UnifiedOffer.Category(null, category),
                    new UnifiedOffer.Rating(ratingVal, reviewsVal, null),
                    new UnifiedOffer.Seller("AMAZON_BR", "Amazon.com.br", true, "PRIME"),
                    new UnifiedOffer.Shipping(
                            freeShipping,
                            freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                            "FBA_PRIME"
                    ),
                    new UnifiedOffer.Stock(true, null),
                    new UnifiedOffer.Timestamps(now, expiresAt),
                    contentHash
            ));
        }
        return out;
    }

    private static String extractLastAsin(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return null;
        }
        int start = Math.max(0, prefix.length() - 900);
        Matcher m = SEARCH_RESULT_ASIN_PATTERN.matcher(prefix.substring(start));
        String found = null;
        while (m.find()) {
            found = m.group(1).toUpperCase(Locale.ROOT);
        }
        return found;
    }

    private static String extractSearchCardTitle(String card) {
        String h2Title = null;
        Matcher h2 = SEARCH_H2_PATTERN.matcher(card);
        if (h2.find()) {
            String stripped = decodeHtmlEntities(h2.group(1).replaceAll("<[^>]+>", " "));
            if (!stripped.isBlank()) {
                h2Title = stripped;
            }
        }
        String altTitle = null;
        Matcher alt = SEARCH_IMG_ALT_PATTERN.matcher(card);
        if (alt.find()) {
            String clean = decodeHtmlEntities(alt.group(1));
            if (!clean.isBlank()) {
                altTitle = clean;
            }
        }
        if (h2Title != null && !h2Title.endsWith("...")) {
            return (altTitle != null && !altTitle.endsWith("...") && altTitle.length() > h2Title.length())
                    ? altTitle
                    : h2Title;
        }
        if (altTitle != null && !altTitle.endsWith("...")) {
            return altTitle;
        }
        return h2Title != null ? h2Title : altTitle;
    }

    private static String extractSearchCardImage(String card) {
        Matcher m = SEARCH_IMG_SRC_PATTERN.matcher(card);
        if (!m.find()) {
            return null;
        }
        String candidate = m.group(1).trim().replace("&amp;", "&")
                .replace("_AC_UL320_.", "_AC_UL640_QL65_.");
        return isSafeAmazonImageUrl(candidate) ? candidate : null;
    }

    private static BigDecimal extractSearchCardCurrentPrice(String card) {
        Matcher m = SEARCH_CARD_PRICE_PATTERN.matcher(card);
        if (!m.find()) {
            m = SEARCH_CARD_PRICE_FALLBACK_PATTERN.matcher(card);
            if (!m.find()) {
                return null;
            }
        }
        return parseDecimalOrNull(m.group(1) + "," + m.group(2));
    }

    private static BigDecimal extractSearchCardBasisPrice(String card) {
        Matcher strike = SEARCH_CARD_STRIKE_BASIS_PATTERN.matcher(card);
        if (strike.find()) {
            return parseDecimalOrNull(strike.group(1));
        }
        Matcher fallback = SEARCH_CARD_TEXT_BASIS_PATTERN.matcher(card);
        if (fallback.find()) {
            return parseDecimalOrNull(fallback.group(1));
        }
        return null;
    }

    private static BigDecimal extractSearchCardRating(String card) {
        Matcher m = SEARCH_CARD_RATING_PATTERN.matcher(card);
        if (!m.find()) {
            return null;
        }
        return parseDecimalOrNull(m.group(1));
    }

    private static Integer extractSearchCardReviews(String card) {
        Matcher m = SEARCH_CARD_REVIEWS_PATTERN.matcher(card);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.parseInt(m.group(1).replace(".", "").trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String decodeHtmlEntities(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = raw.replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ");
        Matcher hex = NUMERIC_HEX_ENTITY_PATTERN.matcher(s);
        StringBuilder hexOut = new StringBuilder();
        while (hex.find()) {
            try {
                int cp = Integer.parseInt(hex.group(1), 16);
                hex.appendReplacement(hexOut, Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception ex) {
                hex.appendReplacement(hexOut, "");
            }
        }
        hex.appendTail(hexOut);
        Matcher dec = NUMERIC_DEC_ENTITY_PATTERN.matcher(hexOut.toString());
        StringBuilder decOut = new StringBuilder();
        while (dec.find()) {
            try {
                int cp = Integer.parseInt(dec.group(1));
                dec.appendReplacement(decOut, Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception ex) {
                dec.appendReplacement(decOut, "");
            }
        }
        dec.appendTail(decOut);
        return decOut.toString().replaceAll("\\s+", " ").trim();
    }

    static String normalizeSearchQuery(String raw) {
        String norm = normalizeKeyword(raw).replaceAll("\\s+", " ");
        if (norm.isEmpty()) {
            return "";
        }
        norm = norm.replaceAll("\\bair\\s*f[ry]e[iy]?r?s?\\b", "air fryer")
                .replaceAll("\\bairfryers?\\b", "air fryer")
                .replaceAll("\\bmouse\\s*pads?\\b", "mousepad")
                .replaceAll("\\btvs\\b", "smart tv");
        return norm.trim();
    }

    static boolean matchesSiteStripeCatalogItem(AmazonSiteStripeOfferRequest item, String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return true;
        }
        String haystack = normalizeKeyword(item.title() + " " + (item.category() == null ? "" : item.category()));
        if (haystack.contains(normalizedQuery)) {
            return true;
        }
        if ("air fryer".equals(normalizedQuery)) {
            return haystack.contains("air fryer") || haystack.contains("airfryer") || haystack.contains("fritadeira");
        }
        if ("mousepad".equals(normalizedQuery)) {
            return haystack.contains("mousepad") || haystack.contains("mouse pad");
        }
        if ("smart tv".equals(normalizedQuery) || "tv".equals(normalizedQuery)) {
            return haystack.matches(".*\\btv\\b.*") || haystack.contains("televisor")
                    || haystack.contains("qled") || haystack.contains("oled");
        }
        String[] tokens = normalizedQuery.split("\\s+");
        for (String token : tokens) {
            if (token.isBlank()) {
                continue;
            }
            if (!matchesCatalogToken(haystack, token)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesCatalogToken(String haystack, String token) {
        if ("tv".equals(token)) {
            return haystack.matches(".*\\btv\\b.*") || haystack.contains("televisor");
        }
        if ("mousepad".equals(token)) {
            return haystack.contains("mousepad") || haystack.contains("mouse pad");
        }
        if ("airfryer".equals(token)) {
            return haystack.contains("air fryer") || haystack.contains("airfryer") || haystack.contains("fritadeira");
        }
        if (haystack.contains(token)) {
            return true;
        }
        if (token.length() >= 4 && token.endsWith("s")) {
            return haystack.contains(token.substring(0, token.length() - 1));
        }
        return false;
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
        String urlAffiliate = hasValidSiteStripeAffiliateUrl(detailUrl)
                ? detailUrl
                : buildAffiliateUrl(detailUrl, defaultSubId(null));
        String imageUrl = sanitizeExternalUrl(
                rawItem.path("Images").path("Primary").path("Large").path("URL").asText(null));

        boolean freeShipping = listing.path("DeliveryInfo").path("IsFreeShippingEligible").asBoolean(false);
        String availabilityMsg = listing.path("Availability").path("Message").asText("Em estoque");
        boolean inStock = !availabilityMsg.toLowerCase(Locale.ROOT).contains("indispon");

        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(4 * 3600);
        UnifiedOffer.Coupon coupon = extractCreatorsApiCoupon(listing, expiresAt);
        String rawCategory = rawItem.path("ItemInfo").path("Classifications").path("ProductGroup").path("DisplayValue").asText("");
        String canonicalCategory = CategoryTaxonomy.resolve(rawCategory, title, CategoryTaxonomy.OUTROS);
        String skuCanonical = deduplicator.computeCanonicalSku(ean, title);
        String contentHash = normalizer.computeContentHash(
                RetailerId.AMAZON, externalId, pricing.currentPrice(),
                coupon != null ? coupon.code() : null, inStock);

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
                coupon,
                new UnifiedOffer.Category(null, canonicalCategory),
                null,
                new UnifiedOffer.Seller("AMAZON_BR", "Amazon.com.br", true, "PRIME"),
                new UnifiedOffer.Shipping(
                        freeShipping,
                        freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                        "FBA_PRIME"
                ),
                new UnifiedOffer.Stock(inStock, null),
                new UnifiedOffer.Timestamps(now, expiresAt),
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
                effectiveCurrentPrice = live.currentPrice();
                if (live.originalPrice() != null) {
                    effectiveOriginalPrice = live.originalPrice().compareTo(live.currentPrice()) > 0
                            ? live.originalPrice()
                            : live.currentPrice();
                } else if (req.currentPrice() != null && live.currentPrice().compareTo(req.currentPrice()) > 0) {
                    effectiveOriginalPrice = live.currentPrice();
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
        String cleanTitle = req.title().trim();
        String categoryName = CategoryTaxonomy.resolve(req.category(), cleanTitle, CategoryTaxonomy.OUTROS);

        UnifiedOffer.Rating rating = (req.rating() != null || req.reviewsCount() != null)
                ? new UnifiedOffer.Rating(req.rating(), req.reviewsCount(), null)
                : null;

        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(24 * 3600L);
        UnifiedOffer.Coupon coupon = resolveSiteStripeCoupon(req, live, expiresAt);
        String skuCanonical = deduplicator.computeCanonicalSku(null, cleanTitle);
        String contentHash = normalizer.computeContentHash(
                RetailerId.AMAZON, externalId, pricing.currentPrice(),
                coupon != null ? coupon.code() : null, true);

        String connectorSource = isCampaign1212Tag(req.campaignTag())
                ? "AMAZON_SITESTRIPE_12_12"
                : "AMAZON_SITESTRIPE";

        return new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.AMAZON,
                connectorSource,
                DataSourceMode.REAL,
                externalId,
                null,
                skuCanonical,
                cleanTitle,
                canonicalUrl,
                urlAffiliate,
                cleanImageUrl,
                pricing,
                coupon,
                new UnifiedOffer.Category(null, categoryName),
                rating,
                new UnifiedOffer.Seller("AMAZON_BR", "Amazon.com.br", official, "PRIME"),
                new UnifiedOffer.Shipping(
                        freeShipping,
                        freeShipping ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : null,
                        "FBA_PRIME"
                ),
                new UnifiedOffer.Stock(true, null),
                new UnifiedOffer.Timestamps(now, expiresAt),
                contentHash
        );
    }

    private static boolean isCampaign1212Tag(String tag) {
        if (!notBlank(tag)) {
            return false;
        }
        String norm = tag.trim().toLowerCase(Locale.ROOT);
        return norm.contains("12.12") || norm.contains("12_12") || norm.contains("1212");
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
                    .header("Accept-Encoding", "gzip")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = IMAGE_HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            String html = readHttpHtmlBody(response, 1_310_720);
            return extractLiveSnapshotFromHtml(html, fetchedAt);
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static String readHttpHtmlBody(HttpResponse<InputStream> response, int maxBytes) throws Exception {
        String encoding = response.headers().firstValue("Content-Encoding").orElse("").toLowerCase(Locale.ROOT);
        try (InputStream raw = response.body()) {
            if (encoding.contains("gzip")) {
                byte[] compressed = raw.readNBytes(maxBytes);
                try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                    return new String(gzip.readNBytes(maxBytes * 2), StandardCharsets.UTF_8);
                }
            }
            return new String(raw.readNBytes(maxBytes), StandardCharsets.UTF_8);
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
        UnifiedOffer.Coupon coupon = extractCouponFromHtml(html, fetchedAt.plusSeconds(24 * 3600L));
        if (imageUrl == null && currentPrice == null && coupon == null) {
            return Optional.empty();
        }
        return Optional.of(new LiveAmazonSnapshot(currentPrice, originalPrice, imageUrl, fetchedAt, coupon));
    }

    public static UnifiedOffer.Coupon extractCouponFromHtml(String html, Instant validUntil) {
        if (html == null || html.isBlank() || containsAntiBotGate(html)) {
            return null;
        }
        String plain = html.replaceAll("<[^>]+>", " ").replace("&nbsp;", " ").replaceAll("\\s+", " ");
        Matcher codeMatcher = HTML_PROMO_CODE_PATTERN.matcher(plain);
        while (codeMatcher.find()) {
            String code = codeMatcher.group(1).trim().toUpperCase(Locale.ROOT);
            if (code.length() < 4 || IGNORED_COUPON_TOKENS.contains(code)) {
                continue;
            }
            int end = Math.min(plain.length(), codeMatcher.end() + 140);
            int start = Math.max(0, codeMatcher.start() - 60);
            String window = plain.substring(start, end);
            DiscountInfo discount = parseDiscountInfo(window);
            return new UnifiedOffer.Coupon(code, window.trim(), discount.value(), discount.type(), validUntil);
        }

        Matcher vpcMatcher = HTML_VPC_COUPON_PATTERN.matcher(html);
        if (vpcMatcher.find()) {
            String snippet = vpcMatcher.group(1).replaceAll("<[^>]+>", " ").replace("&nbsp;", " ").replaceAll("\\s+", " ").trim();
            DiscountInfo discount = parseDiscountInfo(snippet);
            if (discount.value() != null) {
                String desc = snippet.isBlank() ? "Cupom Amazon na página" : snippet;
                if (desc.length() > 250) {
                    desc = desc.substring(0, 250);
                }
                return new UnifiedOffer.Coupon(null, desc, discount.value(), discount.type(), validUntil);
            }
        }
        return null;
    }

    static UnifiedOffer.Coupon extractCreatorsApiCoupon(JsonNode listing, Instant validUntil) {
        if (listing == null || !listing.isObject()) {
            return null;
        }
        JsonNode promotions = listing.path("Promotions");
        if (!promotions.isArray() || promotions.isEmpty()) {
            return null;
        }
        for (JsonNode promo : promotions) {
            if (!promo.isObject()) {
                continue;
            }
            String type = promo.path("Type").asText("");
            String displayName = promo.path("DisplayName").asText("");
            String rawCode = promo.path("PromoCode")
                    .asText(promo.path("CouponCode").asText(promo.path("Code").asText("")))
                    .trim();
            if (rawCode.isEmpty() && notBlank(displayName)) {
                Matcher m = HTML_PROMO_CODE_PATTERN.matcher(displayName);
                if (m.find()) {
                    String candidate = m.group(1).trim().toUpperCase(Locale.ROOT);
                    if (!IGNORED_COUPON_TOKENS.contains(candidate)) {
                        rawCode = candidate;
                    }
                }
            }
            boolean isCouponPromo = notBlank(rawCode)
                    || type.toLowerCase(Locale.ROOT).contains("coupon")
                    || type.toLowerCase(Locale.ROOT).contains("promo")
                    || displayName.toLowerCase(Locale.ROOT).contains("cupom");
            if (!isCouponPromo) {
                continue;
            }

            BigDecimal discountPercent = parseDecimalOrNull(promo.path("DiscountPercent").asText(null));
            BigDecimal discountAmount = parseDecimalOrNull(promo.path("Amount").asText(null));
            String discountType = null;
            BigDecimal discountValue = null;
            if (discountPercent != null && discountPercent.signum() > 0 && discountPercent.compareTo(ONE_HUNDRED) < 0) {
                discountType = "PERCENTAGE";
                discountValue = discountPercent;
            } else if (discountAmount != null && discountAmount.signum() > 0) {
                discountType = "FIXED";
                discountValue = discountAmount;
            } else if (notBlank(displayName)) {
                DiscountInfo parsed = parseDiscountInfo(displayName);
                discountType = parsed.type();
                discountValue = parsed.value();
            }

            String cleanCode = notBlank(rawCode) ? rawCode.toUpperCase(Locale.ROOT) : null;
            if (cleanCode == null && discountValue == null) {
                continue;
            }
            String desc = notBlank(displayName) ? displayName.trim() : "Cupom Amazon";
            return new UnifiedOffer.Coupon(
                    cleanCode,
                    desc,
                    discountValue,
                    discountType != null ? discountType : (cleanCode != null ? "PROMO_CODE" : null),
                    validUntil
            );
        }
        return null;
    }

    private UnifiedOffer.Coupon resolveSiteStripeCoupon(
            AmazonSiteStripeOfferRequest req,
            LiveAmazonSnapshot live,
            Instant validUntil
    ) {
        if (notBlank(req.couponCode()) || req.couponDiscountValue() != null) {
            String code = notBlank(req.couponCode()) ? req.couponCode().trim().toUpperCase(Locale.ROOT) : null;
            String desc = notBlank(req.couponDescription())
                    ? req.couponDescription().trim()
                    : (code != null ? "Cupom " + code + " Amazon" : "Cupom Amazon");
            String type = notBlank(req.couponDiscountType())
                    ? req.couponDiscountType().trim().toUpperCase(Locale.ROOT)
                    : (req.couponDiscountValue() != null ? "FIXED" : "PROMO_CODE");
            return new UnifiedOffer.Coupon(code, desc, req.couponDiscountValue(), type, validUntil);
        }
        if (live != null && live.coupon() != null) {
            return live.coupon();
        }
        return null;
    }

    public boolean hasValidSiteStripeAffiliateUrl(String rawUrl) {
        if (!notBlank(rawUrl)) {
            return false;
        }
        try {
            String clean = sanitizeExternalUrl(rawUrl);
            if (clean == null) {
                return false;
            }
            URI uri = URI.create(clean);
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            String normHost = host.toLowerCase(Locale.ROOT);
            if (!"amazon.com.br".equals(normHost) && !"www.amazon.com.br".equals(normHost)) {
                return false;
            }
            String expectedTag = getEffectivePartnerTag();
            String query = uri.getRawQuery();
            if (!notBlank(query)) {
                return false;
            }
            for (String param : query.split("&")) {
                int eq = param.indexOf('=');
                if (eq > 0 && "tag".equals(param.substring(0, eq))) {
                    String val = java.net.URLDecoder.decode(param.substring(eq + 1), StandardCharsets.UTF_8).trim();
                    if (expectedTag.equals(val)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception ex) {
            return false;
        }
    }

    public Optional<UnifiedOffer> enforceSiteStripeAffiliateUrl(UnifiedOffer offer) {
        if (offer == null || offer.retailer() != RetailerId.AMAZON) {
            return Optional.ofNullable(offer);
        }
        if (hasValidSiteStripeAffiliateUrl(offer.urlAffiliate())) {
            return Optional.of(offer);
        }
        String candidateSource = null;
        if (isAmazonWebUrl(offer.urlAffiliate())) {
            candidateSource = offer.urlAffiliate();
        } else if (isAmazonWebUrl(offer.urlOriginal())) {
            candidateSource = offer.urlOriginal();
        } else {
            Optional<String> asin = extractAsin(offer.externalId());
            if (asin.isPresent()) {
                candidateSource = "https://www.amazon.com.br/dp/" + asin.get();
            }
        }
        if (candidateSource == null) {
            return Optional.empty();
        }
        try {
            String rebuilt = buildAffiliateUrl(candidateSource, null);
            if (!hasValidSiteStripeAffiliateUrl(rebuilt)) {
                return Optional.empty();
            }
            return Optional.of(new UnifiedOffer(
                    offer.internalId(), offer.retailer(), offer.connectorSource(), offer.dataSourceMode(),
                    offer.externalId(), offer.eanGtin(), offer.skuCanonical(), offer.title(),
                    offer.urlOriginal(), rebuilt, offer.imageUrl(), offer.pricing(), offer.coupon(),
                    offer.category(), offer.rating(), offer.seller(), offer.shipping(), offer.stock(),
                    offer.timestamps(), offer.contentHash()
            ));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private boolean isAmazonWebUrl(String rawUrl) {
        if (!notBlank(rawUrl)) {
            return false;
        }
        try {
            String clean = sanitizeExternalUrl(rawUrl);
            if (clean == null) {
                return false;
            }
            String host = URI.create(clean).getHost();
            if (host == null) {
                return false;
            }
            String norm = host.toLowerCase(Locale.ROOT);
            return "amazon.com.br".equals(norm) || "www.amazon.com.br".equals(norm);
        } catch (Exception ex) {
            return false;
        }
    }

    private static DiscountInfo parseDiscountInfo(String text) {
        if (!notBlank(text)) {
            return new DiscountInfo(null, null);
        }
        Matcher pct = PERCENT_DISCOUNT_PATTERN.matcher(text);
        if (pct.find()) {
            BigDecimal val = parseDecimalOrNull(pct.group(1));
            if (val != null && val.signum() > 0 && val.compareTo(ONE_HUNDRED) < 0) {
                return new DiscountInfo("PERCENTAGE", val);
            }
        }
        Matcher fixed = FIXED_BRL_DISCOUNT_PATTERN.matcher(text);
        if (fixed.find()) {
            BigDecimal val = parseDecimalOrNull(fixed.group(1));
            if (val != null && val.signum() > 0) {
                return new DiscountInfo("FIXED", val);
            }
        }
        return new DiscountInfo(null, null);
    }

    private record DiscountInfo(String type, BigDecimal value) {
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

