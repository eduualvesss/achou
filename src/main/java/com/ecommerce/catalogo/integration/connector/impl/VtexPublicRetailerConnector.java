package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorExecutionException;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.text.NumberFormat;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Conector público em tempo real para lojas oficiais brasileiras com API aberta VTEX Catalog System
 * (Samsung, Motorola, Acer, Electrolux, Polishop, Oster e Philco).
 */
public class VtexPublicRetailerConnector extends AbstractRetailerConnector {

    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final BigDecimal MIN_DISCOUNT_PCT = new BigDecimal("15.00");
    private static final BigDecimal MAX_DISCOUNT_PCT = new BigDecimal("90.00");
    private static final int STOCK_SENTINEL_THRESHOLD = 5000;
    private static final Pattern SERVICE_TITLE_PATTERN =
            Pattern.compile("^(garantia estendida|seguro|instalacao|instalação)\\b.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern VTEX_COUPON_CODE_PATTERN = Pattern.compile(
            "(?i)\\bcupom\\s+([A-Z0-9_-]{4,24})\\b");
    private static final Pattern PERCENT_PATTERN = Pattern.compile("(\\d+(?:[.,]\\d{1,2})?)\\s*%");
    private static final Pattern FIXED_BRL_PATTERN = Pattern.compile("R\\$\\s*(\\d+(?:\\.\\d{3})*(?:,\\d{1,2})?)");
    private static final Set<String> IGNORED_VTEX_COUPON_TOKENS = Set.of(
            "PARA", "EXCLUSIVO", "EXCLUSIVA", "SEMANA", "COPA", "HOJE", "DESCONTO", "OFICIAL",
            "LOJA", "SITE", "PRIMEIRA", "COMPRA", "GRATIS", "FRETE", "CARRINHO", "CLUBE",
            "CLIENTES", "ESPECIAL", "SUPER", "MEGA", "PROMO", "OFERTA", "VALIDO", "AQUI"
    );

    private final IntegrationProperties.VtexStore storeConfig;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public VtexPublicRetailerConnector(
            RetailerId retailerId,
            IntegrationProperties.VtexStore storeConfig,
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient restClient,
            ObjectMapper objectMapper
    ) {
        super(
                retailerId,
                storeConfig.isEnabled(),
                storeConfig.isSandboxMode(),
                properties,
                resilienceExecutor,
                normalizer,
                deduplicator,
                clock
        );
        this.storeConfig = storeConfig;
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    @Override
    protected double getMaxTps() {
        return 5.0;
    }

    @Override
    public boolean hasRealCredentials() {
        return notBlank(storeConfig.getBaseUrl());
    }

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        int size = Math.max(36, Math.min(48, criteria.limit() * 4));
        int page = Math.max(1, criteria.page());
        int from = (page - 1) * size;
        int to = from + size - 1;

        UriComponentsBuilder builder = UriComponentsBuilder
                .fromHttpUrl(trimTrailingSlash(storeConfig.getBaseUrl()) + "/api/catalog_system/pub/products/search")
                .queryParam("_from", from)
                .queryParam("_to", to);

        if (notBlank(criteria.keyword())) {
            builder.queryParam("ft", criteria.keyword().trim());
        } else {
            String orderBy = notBlank(storeConfig.getDefaultOrderBy())
                    ? storeConfig.getDefaultOrderBy()
                    : "OrderByTopSaleDESC";
            builder.queryParam("O", orderBy);
        }

        JsonNode arr = executeVtexGet(builder.build().encode().toUri());
        return parseProducts(arr, DataSourceMode.REAL);
    }

    @Override
    protected Optional<UnifiedOffer> executeRealGetOffer(String externalId) {
        String cleanId = externalId.replace("SANDBOX-", "").trim();
        URI uri = UriComponentsBuilder
                .fromHttpUrl(trimTrailingSlash(storeConfig.getBaseUrl()) + "/api/catalog_system/pub/products/search")
                .queryParam("fq", "productId:" + cleanId)
                .build()
                .encode()
                .toUri();
        JsonNode arr = executeVtexGet(uri);
        List<UnifiedOffer> parsed = parseProducts(arr, DataSourceMode.REAL);
        return parsed.stream().findFirst();
    }

    @Override
    public UnifiedOffer normalize(JsonNode rawItem, DataSourceMode mode) {
        return normalizeProduct(rawItem, mode)
                .orElseThrow(() -> new ConnectorExecutionException(
                        retailerId, "Produto VTEX sem item elegível com desconto válido", false));
    }

    @Override
    public String buildAffiliateUrl(String originalUrl, String campaignSubId) {
        String clean = sanitizeExternalUrl(originalUrl);
        if (clean == null) {
            throw new com.ecommerce.catalogo.exception.RegraDeNegocioException(
                    "originalUrl é obrigatória para gerar link da oferta");
        }
        String subId = notBlank(campaignSubId) ? campaignSubId : defaultSubId(null);
        String sep = clean.contains("?") ? "&" : "?";
        return clean
                + sep + "utm_source=acho"
                + "&utm_medium=vitrine"
                + "&utm_campaign=" + URLEncoder.encode(subId, StandardCharsets.UTF_8);
    }

    private List<UnifiedOffer> parseProducts(JsonNode arr, DataSourceMode mode) {
        if (!arr.isArray()) {
            return List.of();
        }
        List<UnifiedOffer> offers = new ArrayList<>();
        for (JsonNode product : arr) {
            normalizeProduct(product, mode).ifPresent(offers::add);
        }
        // Mantém a ordem natural da VTEX (estável), promovendo ofertas com cupom real ao topo.
        offers.sort(Comparator.comparingInt((UnifiedOffer o) -> o.coupon() != null ? 0 : 1));
        return offers;
    }

    private Optional<UnifiedOffer> normalizeProduct(JsonNode product, DataSourceMode mode) {
        if (product == null || !product.isObject()) {
            return Optional.empty();
        }
        String rawTitle = product.path("productName").asText("").trim();
        if (!notBlank(rawTitle) || SERVICE_TITLE_PATTERN.matcher(rawTitle).matches()) {
            return Optional.empty();
        }

        JsonNode items = product.path("items");
        if (!items.isArray() || items.isEmpty()) {
            return Optional.empty();
        }

        SelectedSku selected = null;
        for (JsonNode item : items) {
            selected = trySelectSku(item);
            if (selected != null) {
                break;
            }
        }
        if (selected == null) {
            return Optional.empty();
        }

        String rawProductId = product.path("productId").asText(selected.item().path("itemId").asText("0"));
        String externalId = mode == DataSourceMode.SANDBOX && !rawProductId.startsWith("SANDBOX-")
                ? "SANDBOX-" + rawProductId
                : rawProductId;
        String title = mode == DataSourceMode.SANDBOX && !rawTitle.startsWith("[SANDBOX]")
                ? "[SANDBOX] " + rawTitle
                : rawTitle;

        BigDecimal pixPrice = extractPixPrice(selected.offer().path("Installments"), selected.price());
        String installmentText = extractBestInstallmentText(selected.offer().path("Installments"));
        UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                selected.price(), selected.listPrice(), "BRL", installmentText, pixPrice, false);

        String ean = cleanEan(selected.item().path("ean").asText(null));
        String urlOriginal = resolveProductUrl(product.path("link").asText(null), rawProductId);
        if (urlOriginal == null) {
            return Optional.empty();
        }
        String canonicalCategory = resolveCanonicalCategory(product.path("categories"), title);
        String urlAffiliate = buildAffiliateUrl(urlOriginal, defaultSubId(canonicalCategory));
        String imageUrl = resolveHttpsImage(selected.item().path("images"));

        Integer rawQty = selected.offer().has("AvailableQuantity")
                ? selected.offer().path("AvailableQuantity").asInt(0)
                : null;
        Integer visibleStock = (rawQty != null && rawQty > 0 && rawQty < STOCK_SENTINEL_THRESHOLD) ? rawQty : null;

        String payloadSellerName = selected.sellerName();
        boolean hasConfiguredOfficial = notBlank(storeConfig.getOfficialSellerName());
        String sellerName = hasConfiguredOfficial
                ? storeConfig.getOfficialSellerName()
                : (notBlank(payloadSellerName) ? payloadSellerName : retailerId.getDisplayName());
        boolean isOfficialStore = hasConfiguredOfficial
                || sellerName.toLowerCase(Locale.ROOT).contains(retailerId.getDisplayName().toLowerCase(Locale.ROOT));
        String reputation = isOfficialStore ? "OFFICIAL_STORE" : "MARKETPLACE";

        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(6 * 3600);
        UnifiedOffer.Coupon coupon = extractCoupon(product, selected.offer(), expiresAt);
        String skuCanonical = deduplicator.computeCanonicalSku(ean, title);
        String contentHash = normalizer.computeContentHash(
                retailerId, externalId, pricing.currentPrice(),
                coupon != null ? coupon.code() : null, true);

        return Optional.of(new UnifiedOffer(
                UUID.randomUUID().toString(),
                retailerId,
                mode == DataSourceMode.SANDBOX ? retailerId.name() + "_SANDBOX" : "VTEX_PUBLIC_API",
                mode,
                externalId,
                ean,
                skuCanonical,
                title,
                urlOriginal,
                urlAffiliate,
                imageUrl,
                pricing,
                coupon,
                new UnifiedOffer.Category(null, canonicalCategory),
                null,
                new UnifiedOffer.Seller(retailerId.name(), sellerName, isOfficialStore, reputation),
                new UnifiedOffer.Shipping(false, null, isOfficialStore ? "OFFICIAL_STORE" : "MARKETPLACE"),
                new UnifiedOffer.Stock(true, visibleStock),
                new UnifiedOffer.Timestamps(now, expiresAt),
                contentHash
        ));
    }

    static UnifiedOffer.Coupon extractCoupon(JsonNode product, JsonNode commercialOffer, Instant expiresAt) {
        List<String> texts = new ArrayList<>();
        JsonNode clusters = product != null ? product.path("clusterHighlights") : null;
        if (clusters != null && clusters.isObject()) {
            clusters.fields().forEachRemaining(entry -> texts.add(entry.getValue().asText("")));
        }
        if (commercialOffer != null && commercialOffer.isObject()) {
            for (String field : List.of("PromotionTeasers", "Teasers")) {
                JsonNode arr = commercialOffer.path(field);
                if (arr.isArray()) {
                    for (JsonNode t : arr) {
                        texts.add(t.path("Name").asText(""));
                    }
                }
            }
        }

        for (String raw : texts) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Matcher m = VTEX_COUPON_CODE_PATTERN.matcher(raw);
            while (m.find()) {
                String code = m.group(1).toUpperCase(Locale.ROOT).replaceAll("^[-_]+|[-_]+$", "");
                if (code.length() < 4 || IGNORED_VTEX_COUPON_TOKENS.contains(code)) {
                    continue;
                }
                String discountType = null;
                BigDecimal discountValue = null;
                Matcher pct = PERCENT_PATTERN.matcher(raw);
                if (pct.find()) {
                    BigDecimal val = parseDecimalOrNull(pct.group(1));
                    if (val != null && val.signum() > 0 && val.compareTo(ONE_HUNDRED) < 0) {
                        discountType = "PERCENTAGE";
                        discountValue = val;
                    }
                } else {
                    Matcher fixed = FIXED_BRL_PATTERN.matcher(raw);
                    if (fixed.find()) {
                        BigDecimal val = parseDecimalOrNull(fixed.group(1));
                        if (val != null && val.signum() > 0) {
                            discountType = "FIXED";
                            discountValue = val;
                        }
                    }
                }
                return new UnifiedOffer.Coupon(code, raw.trim(), discountValue, discountType, expiresAt);
            }
        }
        return null;
    }

    private SelectedSku trySelectSku(JsonNode item) {
        JsonNode sellers = item.path("sellers");
        if (!sellers.isArray() || sellers.isEmpty()) {
            return null;
        }
        JsonNode chosenSeller = sellers.get(0);
        for (JsonNode s : sellers) {
            if (s.path("sellerDefault").asBoolean(false)) {
                chosenSeller = s;
                break;
            }
        }
        JsonNode offer = chosenSeller.path("commertialOffer");
        if (!offer.isObject()) {
            return null;
        }
        int qty = offer.path("AvailableQuantity").asInt(0);
        boolean isAvailable = offer.path("IsAvailable").asBoolean(qty > 0);
        if (!isAvailable || qty <= 0) {
            return null;
        }
        BigDecimal price = parseDecimalOrNull(offer.path("Price").asText(null));
        BigDecimal listPrice = parseDecimalOrNull(offer.path("ListPrice").asText(null));
        if (price == null || price.signum() <= 0 || listPrice == null || listPrice.compareTo(price) <= 0) {
            return null;
        }
        BigDecimal discountPct = listPrice.subtract(price)
                .multiply(ONE_HUNDRED)
                .divide(listPrice, 2, RoundingMode.HALF_UP);
        if (discountPct.compareTo(MIN_DISCOUNT_PCT) < 0 || discountPct.compareTo(MAX_DISCOUNT_PCT) > 0) {
            return null;
        }
        String sellerName = chosenSeller.path("sellerName").asText(null);
        return new SelectedSku(item, offer, price, listPrice, sellerName);
    }

    private BigDecimal extractPixPrice(JsonNode installments, BigDecimal currentPrice) {
        if (!installments.isArray()) {
            return null;
        }
        BigDecimal bestPix = null;
        for (JsonNode inst : installments) {
            String payName = inst.path("PaymentSystemName").asText("");
            String group = inst.path("PaymentSystemGroupName").asText("");
            if (!payName.toLowerCase(Locale.ROOT).contains("pix")
                    && !group.toLowerCase(Locale.ROOT).contains("instant")) {
                continue;
            }
            BigDecimal val = parseDecimalOrNull(inst.path("TotalValuePlusInterestRate")
                    .asText(inst.path("Value").asText(null)));
            if (val != null && val.signum() > 0 && val.compareTo(currentPrice) < 0) {
                if (bestPix == null || val.compareTo(bestPix) < 0) {
                    bestPix = val;
                }
            }
        }
        return bestPix;
    }

    private String extractBestInstallmentText(JsonNode installments) {
        if (!installments.isArray()) {
            return null;
        }
        int bestCount = 0;
        BigDecimal bestValue = null;
        for (JsonNode inst : installments) {
            int count = inst.path("NumberOfInstallments").asInt(0);
            BigDecimal interest = parseDecimalOrNull(inst.path("InterestRate").asText("0"));
            BigDecimal value = parseDecimalOrNull(inst.path("Value").asText(null));
            if (count > 1 && value != null && value.signum() > 0
                    && (interest == null || interest.signum() == 0)
                    && count > bestCount) {
                bestCount = count;
                bestValue = value;
            }
        }
        if (bestCount <= 1 || bestValue == null) {
            return null;
        }
        NumberFormat br = NumberFormat.getNumberInstance(Locale.of("pt", "BR"));
        br.setMinimumFractionDigits(2);
        br.setMaximumFractionDigits(2);
        return bestCount + "x de R$ " + br.format(bestValue) + " sem juros";
    }

    private String resolveProductUrl(String rawLink, String productId) {
        String base = trimTrailingSlash(storeConfig.getBaseUrl());
        String candidate = rawLink;
        if (!notBlank(candidate)) {
            candidate = base + "/p/" + productId;
        } else if (candidate.startsWith("/")) {
            candidate = base + candidate;
        }
        if (candidate.startsWith("http://")) {
            candidate = "https://" + candidate.substring("http://".length());
        }
        return sanitizeExternalUrl(candidate);
    }

    private String resolveHttpsImage(JsonNode images) {
        if (!images.isArray() || images.isEmpty()) {
            return null;
        }
        String raw = images.get(0).path("imageUrl").asText(null);
        if (!notBlank(raw)) {
            return null;
        }
        if (raw.startsWith("http://")) {
            raw = "https://" + raw.substring("http://".length());
        }
        return sanitizeExternalUrl(raw);
    }

    private String resolveCanonicalCategory(JsonNode categories, String title) {
        StringBuilder sb = new StringBuilder();
        if (categories.isArray() && !categories.isEmpty()) {
            sb.append(categories.get(0).asText("")).append(' ');
        }
        sb.append(title == null ? "" : title);
        String text = Normalizer.normalize(sb.toString(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);

        if (text.contains("smartphone") || text.contains("celular") || text.contains("galaxy s")
                || text.contains("galaxy a") || text.contains("galaxy z") || text.contains("moto g")
                || text.contains("edge ") || text.contains("razr") || text.contains("tablet")
                || text.contains("galaxy tab")) {
            return "CELULARES";
        }
        if (text.contains("notebook") || text.contains("monitor") || text.contains("desktop")
                || text.contains("teclado") || text.contains("mouse") || text.contains("ssd")
                || text.contains("chromebook") || text.contains("predator") || text.contains("nitro")
                || text.contains("aspire") || text.contains("informatica")) {
            return "INFORMATICA";
        }
        if (text.contains("smart tv") || text.contains("televisor") || text.contains("oled")
                || text.contains("qled") || text.contains("uhd") || text.contains("tv ")) {
            return "TV_E_VIDEO";
        }
        if (text.contains("fone") || text.contains("buds") || text.contains("headset")
                || text.contains("soundbar") || text.contains("caixa de som")) {
            return "AUDIO";
        }
        if (text.contains("console") || text.contains("playstation") || text.contains("xbox")
                || text.contains("nintendo") || text.contains("gamer")) {
            return "GAMES";
        }
        if (text.contains("geladeira") || text.contains("refrigerador") || text.contains("lavadora")
                || text.contains("maquina de lavar") || text.contains("lava e seca") || text.contains("fogao")
                || text.contains("cooktop") || text.contains("micro-ondas") || text.contains("lava-loucas")
                || text.contains("ar-condicionado") || text.contains("eletrodomesticos")) {
            return "ELETRODOMESTICOS";
        }
        if (text.contains("airfryer") || text.contains("air fryer") || text.contains("fritadeira")
                || text.contains("cafeteira") || text.contains("aspirador") || text.contains("liquidificador")
                || text.contains("panela") || text.contains("batedeira") || text.contains("forno")
                || text.contains("ventilador") || text.contains("ferro") || text.contains("cozinha")) {
            return "ELETROPORTATEIS";
        }
        if (text.contains("secador") || text.contains("chapinha") || text.contains("escova")
                || text.contains("barbeador") || text.contains("beleza") || text.contains("modelador")) {
            return "BELEZA";
        }
        if (text.contains("pet")) {
            return "PET";
        }
        if (text.contains("casa") || text.contains("colchao") || text.contains("travesseiro")) {
            return "CASA";
        }
        if (text.contains("moda") || text.contains("camiseta") || text.contains("tenis")) {
            return "MODA";
        }
        return notBlank(storeConfig.getDefaultCategory()) ? storeConfig.getDefaultCategory() : "OUTROS";
    }

    private String cleanEan(String rawEan) {
        if (!notBlank(rawEan)) {
            return null;
        }
        String digits = rawEan.replaceAll("\\D", "");
        return (digits.length() >= 8 && digits.length() <= 14) ? digits : null;
    }

    private JsonNode executeVtexGet(URI uri) {
        return fetchJsonHandlingGzip(restClient, uri, objectMapper, retailerId, "[]");
    }

    public static JsonNode fetchJsonHandlingGzip(
            RestClient client,
            URI uri,
            ObjectMapper mapper,
            RetailerId retailerId,
            String emptyFallback
    ) {
        try {
            byte[] raw = client.get()
                    .uri(uri)
                    .accept(MediaType.APPLICATION_JSON)
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", "AchoOfertasBot/1.0 (+https://acho-ofertas.vercel.app)")
                    .retrieve()
                    .body(byte[].class);
            if (raw == null || raw.length == 0) {
                return mapper.readTree(emptyFallback);
            }
            if (isGzip(raw)) {
                try (InputStream gzip = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                    return mapper.readTree(gzip);
                }
            }
            return mapper.readTree(raw);
        } catch (org.springframework.web.client.RestClientException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorExecutionException(
                    retailerId, "Erro ao processar resposta publica (" + retailerId + "): " + e.getMessage(), false, e);
        }
    }

    private static boolean isGzip(byte[] raw) {
        return raw.length >= 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    @Override
    protected List<UnifiedOffer> executeSandboxSearch(SearchCriteria criteria) {
        try {
            String sellerName = notBlank(storeConfig.getOfficialSellerName())
                    ? storeConfig.getOfficialSellerName()
                    : retailerId.getDisplayName();
            String base = notBlank(storeConfig.getBaseUrl())
                    ? trimTrailingSlash(storeConfig.getBaseUrl())
                    : "https://loja.exemplo.com.br";
            String sampleJson = """
                    [
                      {
                        "productId": "VTEX-%s-101",
                        "productName": "Produto Oficial %s Smart Pro",
                        "link": "%s/produto-oficial-smart-pro/p",
                        "categories": ["/Eletronicos/"],
                        "items": [
                          {
                            "itemId": "101",
                            "ean": "7891000000101",
                            "images": [{ "imageUrl": "%s/arquivos/produto-smart-pro.jpg" }],
                            "sellers": [
                              {
                                "sellerId": "1",
                                "sellerName": "%s",
                                "sellerDefault": true,
                                "commertialOffer": {
                                  "Price": 799.90,
                                  "ListPrice": 1199.90,
                                  "AvailableQuantity": 99999,
                                  "IsAvailable": true,
                                  "Installments": [
                                    { "Value": 79.99, "InterestRate": 0, "NumberOfInstallments": 10, "PaymentSystemName": "Visa" },
                                    { "Value": 759.90, "TotalValuePlusInterestRate": 759.90, "InterestRate": 0, "NumberOfInstallments": 1, "PaymentSystemName": "Pix", "PaymentSystemGroupName": "instantPaymentPaymentGroup" }
                                  ]
                                }
                              }
                            ]
                          }
                        ]
                      }
                    ]
                    """.formatted(
                    retailerId.name().toLowerCase(Locale.ROOT),
                    retailerId.getDisplayName(),
                    base,
                    base,
                    sellerName
            );
            JsonNode arr = objectMapper.readTree(sampleJson);
            String kw = criteria.keyword().toLowerCase(Locale.ROOT);
            List<UnifiedOffer> list = new ArrayList<>();
            for (JsonNode n : arr) {
                if (kw.isBlank() || n.path("productName").asText("").toLowerCase(Locale.ROOT).contains(kw)) {
                    normalizeProduct(n, DataSourceMode.SANDBOX).ifPresent(list::add);
                }
            }
            return list;
        } catch (Exception e) {
            throw new ConnectorExecutionException(retailerId, "Erro no sandbox " + retailerId, false, e);
        }
    }

    @Override
    protected Optional<UnifiedOffer> executeSandboxGetOffer(String externalId) {
        String clean = externalId.replace("SANDBOX-", "");
        return executeSandboxSearch(new SearchCriteria("", null, null, null, Set.of(retailerId), false, 1, 10))
                .stream()
                .filter(o -> o.externalId().endsWith(clean))
                .findFirst();
    }

    private record SelectedSku(JsonNode item, JsonNode offer, BigDecimal price, BigDecimal listPrice, String sellerName) {
    }
}
