package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/**
 * Conector hibrido do KaBuM!:
 * - Quando LOMADEE_API_KEY e LOMADEE_SOURCE_ID estao configuradas, usa a rede oficial de afiliados Lomadee.
 * - Sem chaves privadas, coleta ofertas oficiais diretas em tempo real via catalogo publico v2 do KaBuM!.
 */
public class KabumHybridConnector extends LomadeeRetailerConnector {

    private static final String DEFAULT_PUBLIC_API_URL = "https://servicespub.prod.api.aws.grupokabum.com.br/catalog/v2/products";
    private static final String HAS_OFFER_FILTER_B64 = "eyJoYXNfb2ZmZXIiOlsidHJ1ZSJdfQ==";
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final BigDecimal MIN_REAL_PRICE = new BigDecimal("20.00");
    private static final BigDecimal MIN_DISCOUNT_PCT = new BigDecimal("15.00");
    private static final BigDecimal MAX_DISCOUNT_PCT = new BigDecimal("90.00");

    private final RestClient publicClient;
    private final ObjectMapper mapper;
    private final String publicApiUrl;

    public KabumHybridConnector(
            IntegrationProperties.LomadeeStore storeConfig,
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient restClient,
            ObjectMapper objectMapper
    ) {
        this(storeConfig, properties, resilienceExecutor, normalizer, deduplicator,
                clock, restClient, objectMapper, DEFAULT_PUBLIC_API_URL);
    }

    public KabumHybridConnector(
            IntegrationProperties.LomadeeStore storeConfig,
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient restClient,
            ObjectMapper objectMapper,
            String publicApiUrl
    ) {
        super(RetailerId.KABUM, storeConfig, properties, resilienceExecutor, normalizer, deduplicator, clock, restClient, objectMapper);
        this.publicClient = restClient;
        this.mapper = objectMapper;
        this.publicApiUrl = publicApiUrl;
    }

    @Override
    public boolean hasRealCredentials() {
        return true;
    }

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        if (super.hasRealCredentials()) {
            return super.executeRealSearch(criteria);
        }
        int pageSize = Math.max(20, Math.min(40, criteria.limit() * 2));
        UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(publicApiUrl)
                .queryParam("page_number", Math.max(1, criteria.page()))
                .queryParam("page_size", pageSize)
                .queryParam("facet_filters", HAS_OFFER_FILTER_B64)
                .queryParam("sort", "most_searched");
        if (notBlank(criteria.keyword())) {
            builder.queryParam("query", criteria.keyword().trim());
        }

        URI uri = builder.build().encode().toUri();
        JsonNode root = VtexPublicRetailerConnector.fetchJsonHandlingGzip(
                publicClient, uri, mapper, RetailerId.KABUM, "{\"data\":[]}");
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            return List.of();
        }

        List<UnifiedOffer> offers = new ArrayList<>();
        for (JsonNode item : data) {
            normalizePublicItem(item).ifPresent(offers::add);
        }
        return offers;
    }

    private Optional<UnifiedOffer> normalizePublicItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            return Optional.empty();
        }
        String externalId = item.path("id").asText("").trim();
        JsonNode attrs = item.path("attributes");
        if (externalId.isBlank() || !attrs.isObject()) {
            return Optional.empty();
        }
        if (!attrs.path("available").asBoolean(false) || attrs.path("is_marketplace").asBoolean(true)) {
            return Optional.empty();
        }
        String title = attrs.path("title").asText("").trim();
        if (title.isBlank()) {
            return Optional.empty();
        }

        BigDecimal regPrice = parseDecimalOrNull(attrs.path("price").asText(null));
        BigDecimal oldPrice = parseDecimalOrNull(attrs.path("old_price").asText(null));
        BigDecimal originalPrice = pickMax(oldPrice, regPrice);

        JsonNode offerNode = attrs.path("offer");
        BigDecimal currentPrice;
        BigDecimal pixPrice;
        String promoBadge = null;
        Instant expiresAt = clock.instant().plusSeconds(6 * 3600);

        if (offerNode.isObject()) {
            BigDecimal offerCard = parseDecimalOrNull(offerNode.path("price").asText(null));
            BigDecimal offerPix = parseDecimalOrNull(offerNode.path("price_with_discount").asText(null));
            currentPrice = (offerPix != null && offerPix.signum() > 0) ? offerPix : offerCard;
            pixPrice = offerPix;
            originalPrice = pickMax(originalPrice, offerCard);
            promoBadge = offerNode.path("name").asText(null);
            long endsAt = offerNode.path("ends_at").asLong(0L);
            Instant candidateExp = endsAt > 0 ? Instant.ofEpochSecond(endsAt) : null;
            Instant now = clock.instant();
            if (candidateExp != null && candidateExp.isAfter(now) && candidateExp.isBefore(now.plusSeconds(30L * 86400))) {
                expiresAt = candidateExp;
            }
        } else {
            BigDecimal attrPix = parseDecimalOrNull(attrs.path("price_with_discount").asText(null));
            currentPrice = (attrPix != null && attrPix.signum() > 0) ? attrPix : regPrice;
            pixPrice = attrPix;
        }

        if (currentPrice == null || currentPrice.compareTo(MIN_REAL_PRICE) < 0
                || originalPrice == null || originalPrice.compareTo(currentPrice) <= 0) {
            return Optional.empty();
        }
        BigDecimal discountPct = originalPrice.subtract(currentPrice)
                .multiply(ONE_HUNDRED)
                .divide(originalPrice, 2, RoundingMode.HALF_UP);
        if (discountPct.compareTo(MIN_DISCOUNT_PCT) < 0 || discountPct.compareTo(MAX_DISCOUNT_PCT) > 0) {
            return Optional.empty();
        }

        String slug = attrs.path("product_link").asText("").trim();
        String urlOriginal = sanitizeExternalUrl(slug.isBlank()
                ? "https://www.kabum.com.br/produto/" + externalId
                : "https://www.kabum.com.br/produto/" + externalId + "/" + slug);
        if (urlOriginal == null) {
            return Optional.empty();
        }

        String category = resolveCategory(attrs.path("menu").asText(""), title);
        String subId = notBlank(category) ? defaultSubId(category) : defaultSubId(null);
        String urlAffiliate = urlOriginal
                + (urlOriginal.contains("?") ? "&" : "?")
                + "utm_source=acho&utm_medium=vitrine&utm_campaign="
                + URLEncoder.encode(subId, StandardCharsets.UTF_8);

        String imageUrl = sanitizeExternalUrl(extractImage(attrs));
        String installment = attrs.path("max_installment").asText(null);
        UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                currentPrice, originalPrice, "BRL",
                notBlank(installment) ? installment + " (cartão)" : null, pixPrice, false);

        int reviewCount = attrs.path("number_of_ratings").asInt(0);
        BigDecimal ratingScore = parseDecimalOrNull(attrs.path("average_of_ratings").asText(null));
        UnifiedOffer.Rating rating = (reviewCount > 0 && ratingScore != null && ratingScore.signum() > 0)
                ? new UnifiedOffer.Rating(ratingScore, reviewCount, null)
                : null;

        Integer stockQty = null;
        if (offerNode.isObject() && offerNode.path("quantity_available").asInt(0) > 0) {
            stockQty = offerNode.path("quantity_available").asInt();
        } else if (attrs.path("stock").asInt(0) > 0) {
            stockQty = attrs.path("stock").asInt();
        }

        Instant now = clock.instant();
        String skuCanonical = deduplicator.computeCanonicalSku(null, title);
        String contentHash = normalizer.computeContentHash(
                RetailerId.KABUM, externalId, pricing.currentPrice(), null, true);

        return Optional.of(new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.KABUM,
                "KABUM_PUBLIC_CATALOG",
                DataSourceMode.REAL,
                externalId,
                null,
                skuCanonical,
                title,
                urlOriginal,
                urlAffiliate,
                imageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(attrs.path("menu").asText(null), category),
                rating,
                new UnifiedOffer.Seller("KABUM", "KaBuM! Oficial", true, "OFFICIAL_STORE"),
                new UnifiedOffer.Shipping(attrs.path("has_free_shipping").asBoolean(false), null, "OFFICIAL_STORE"),
                new UnifiedOffer.Stock(true, stockQty),
                new UnifiedOffer.Timestamps(now, expiresAt),
                contentHash
        ));
    }

    private static BigDecimal pickMax(BigDecimal a, BigDecimal b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static String extractImage(JsonNode attrs) {
        JsonNode g = attrs.path("photos").path("g");
        if (g.isArray() && !g.isEmpty()) return g.get(0).asText(null);
        JsonNode imgs = attrs.path("images");
        if (imgs.isArray() && !imgs.isEmpty()) return imgs.get(0).asText(null);
        JsonNode m = attrs.path("photos").path("m");
        if (m.isArray() && !m.isEmpty()) return m.get(0).asText(null);
        return null;
    }

    private static String resolveCategory(String menu, String title) {
        String text = (menu + " " + title).toLowerCase(Locale.ROOT);
        if (text.contains("celular") || text.contains("smartphone") || text.contains("iphone") || text.contains("galaxy")) {
            return "CELULARES";
        }
        if (text.contains("tv") || text.contains("televisor") || text.contains("qled") || text.contains("oled")) {
            return "TV_E_VIDEO";
        }
        if (text.contains("fone") || text.contains("headset") || text.contains("soundbar") || text.contains("caixa de som")) {
            return "AUDIO";
        }
        if (text.contains("console") || text.contains("playstation") || text.contains("xbox") || text.contains("nintendo") || text.contains("games")) {
            return "GAMES";
        }
        if (text.contains("eletrodomest") || text.contains("geladeira") || text.contains("ar-condicionado") || text.contains("ar e ventil")) {
            return "ELETRODOMESTICOS";
        }
        if (text.contains("eletroportat") || text.contains("cafeteira") || text.contains("airfryer") || text.contains("aspirador")) {
            return "ELETROPORTATEIS";
        }
        return "INFORMATICA";
    }
}
