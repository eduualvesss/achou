package com.ecommerce.catalogo.integration.connector.impl.lomadee;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorExecutionException;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/**
 * Conector Oficial Lomadee v3 multi-loja (https://api.lomadee.com.br):
 * consulta exclusivamente as lojas habilitadas na whitelist configurável (lomadee-stores.json),
 * respeita os limites de 60 req/min global e 10 req/min em /affiliate/products,
 * e gera links rastreáveis oficiais https://lmdee.link/deep/{canal}?url=...&mdasc=...
 */
@Component
public class LomadeeCatalogConnector extends AbstractRetailerConnector {

    private static final Logger log = LoggerFactory.getLogger(LomadeeCatalogConnector.class);
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");
    private static final BigDecimal MAX_REALISTIC_DISCOUNT = new BigDecimal("90");

    private final LomadeeApiClient apiClient;
    private final LomadeeStoreWhitelistLoader whitelistLoader;
    private final ObjectMapper objectMapper;

    public LomadeeCatalogConnector(
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            LomadeeApiClient apiClient,
            LomadeeStoreWhitelistLoader whitelistLoader,
            ObjectMapper objectMapper
    ) {
        super(
                RetailerId.LOMADEE,
                properties.getLomadee().isEnabled(),
                properties.getLomadee().isSandboxMode(),
                properties,
                resilienceExecutor,
                normalizer,
                deduplicator,
                clock
        );
        this.apiClient = apiClient;
        this.whitelistLoader = whitelistLoader;
        this.objectMapper = objectMapper;
    }

    @Override
    protected double getMaxTps() {
        return 1.0;
    }

    @Override
    public boolean hasRealCredentials() {
        IntegrationProperties.Lomadee cfg = properties.getLomadee();
        return notBlank(cfg.getApiKey()) && apiClient.resolveChannelIdentifier() != null;
    }

    @Override
    protected List<UnifiedOffer> executeRealSearch(SearchCriteria criteria) {
        List<LomadeeStoreWhitelistLoader.LomadeeStoreEntry> stores = whitelistLoader.loadEnabledProductStores();
        if (stores.isEmpty()) {
            log.info("[LOMADEE] Nenhuma loja habilitada com organizationId válido na whitelist.");
            return List.of();
        }

        int perStoreLimit = Math.max(1, Math.min(100, properties.getLomadee().getMaxProductsPerStore()));
        int targetTotal = Math.max(1, Math.min(200, criteria.limit()));
        String keyword = criteria.keyword() == null ? "" : criteria.keyword().trim();
        BigDecimal minDiscount = properties.getLomadee().getMinDiscountPercentage() != null
                ? properties.getLomadee().getMinDiscountPercentage()
                : new BigDecimal("10.0");
        if (criteria.minDiscountPercentage() != null && criteria.minDiscountPercentage().compareTo(minDiscount) > 0) {
            minDiscount = criteria.minDiscountPercentage();
        }

        List<UnifiedOffer> collected = new ArrayList<>();
        for (LomadeeStoreWhitelistLoader.LomadeeStoreEntry store : stores) {
            if (collected.size() >= targetTotal) {
                break;
            }
            try {
                LomadeeDtos.ProductsResponse response = apiClient.fetchProducts(
                        List.of(store.organizationId()),
                        keyword,
                        criteria.page(),
                        perStoreLimit
                );
                List<LomadeeDtos.ProductItem> items = response != null && response.data() != null
                        ? response.data()
                        : List.of();
                int addedForStore = 0;
                for (LomadeeDtos.ProductItem item : items) {
                    Optional<UnifiedOffer> mapped = toUnifiedOffer(item, store, minDiscount, DataSourceMode.REAL);
                    if (mapped.isPresent()) {
                        collected.add(mapped.get());
                        addedForStore++;
                        if (collected.size() >= targetTotal) {
                            break;
                        }
                    }
                }
                log.info("[LOMADEE] Loja '{}' ({}): {} produto(s) retornados, {} oferta(s) elegível(is) com desconto >= {}%.",
                        store.displayName(), store.slug(), items.size(), addedForStore, minDiscount);
            } catch (ConnectorExecutionException ex) {
                if (ex.getMessage() != null && (ex.getMessage().contains("401") || ex.getMessage().contains("403"))) {
                    throw ex;
                }
                log.warn("[LOMADEE] Falha isolada ao consultar loja '{}' ({}): {}",
                        store.displayName(), store.slug(), ex.getMessage());
            } catch (Exception ex) {
                log.warn("[LOMADEE] Erro inesperado ao consultar loja '{}' ({}): {}",
                        store.displayName(), store.slug(), ex.getMessage());
            }
        }
        return collected;
    }

    @Override
    protected Optional<UnifiedOffer> executeRealGetOffer(String externalId) {
        return Optional.empty();
    }

    @Override
    public UnifiedOffer normalize(JsonNode rawItem, DataSourceMode mode) {
        try {
            LomadeeDtos.ProductItem item = objectMapper.treeToValue(rawItem, LomadeeDtos.ProductItem.class);
            LomadeeStoreWhitelistLoader.LomadeeStoreEntry fallbackStore = findStoreByOrgId(item.organizationId())
                    .orElse(new LomadeeStoreWhitelistLoader.LomadeeStoreEntry(
                            "lomadee", "Lomadee", item.organizationId(), CategoryTaxonomy.OUTROS, true, false, "ATIVA"));
            return toUnifiedOffer(item, fallbackStore, BigDecimal.ZERO, mode)
                    .orElseThrow(() -> new ConnectorExecutionException(RetailerId.LOMADEE,
                            "Produto Lomadee sem preço ou URL válidos para normalização", false));
        } catch (ConnectorExecutionException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ConnectorExecutionException(RetailerId.LOMADEE,
                    "Falha ao normalizar item Lomadee: " + ex.getMessage(), false, ex);
        }
    }

    @Override
    public String buildAffiliateUrl(String originalUrl, String campaignSubId) {
        String subId = notBlank(campaignSubId) ? campaignSubId : defaultSubId(null);
        return apiClient.buildOfficialDeepLink(originalUrl, subId);
    }

    private Optional<UnifiedOffer> toUnifiedOffer(
            LomadeeDtos.ProductItem item,
            LomadeeStoreWhitelistLoader.LomadeeStoreEntry store,
            BigDecimal minDiscountPct,
            DataSourceMode mode
    ) {
        if (item == null || Boolean.FALSE.equals(item.available()) || !notBlank(item.url())) {
            return Optional.empty();
        }

        String rawProductUrl;
        try {
            rawProductUrl = sanitizeExternalUrl(item.url());
        } catch (Exception ex) {
            return Optional.empty();
        }
        if (rawProductUrl == null) {
            return Optional.empty();
        }

        SelectedOption selected = selectBestOption(item, minDiscountPct);
        if (selected == null) {
            return Optional.empty();
        }

        String rawId = notBlank(item.id()) ? item.id().trim()
                : (notBlank(selected.optionId()) ? selected.optionId() : item.mongoId());
        if (!notBlank(rawId)) {
            return Optional.empty();
        }
        String scopedExternalId = store.slug() + ":" + rawId;
        String externalId = mode == DataSourceMode.SANDBOX && !scopedExternalId.startsWith("SANDBOX-")
                ? "SANDBOX-" + scopedExternalId
                : scopedExternalId;

        String title = notBlank(item.name()) ? item.name().trim() : selected.optionName();
        if (!notBlank(title)) {
            return Optional.empty();
        }

        String imageUrl = resolveImageUrl(item, selected.option());
        if (imageUrl == null) {
            return Optional.empty();
        }

        String mdasc = "acho_" + store.slug();
        String urlAffiliate = mode == DataSourceMode.SANDBOX
                ? rawProductUrl
                : apiClient.buildOfficialDeepLink(rawProductUrl, mdasc);

        UnifiedOffer.Pricing pricing = normalizer.buildPricing(
                selected.price(), selected.listPrice(), "BRL", null, null, false);

        String categoryRaw = resolveRawCategory(item);
        String canonicalCategory = CategoryTaxonomy.resolve(
                categoryRaw,
                title,
                notBlank(store.defaultCategory()) ? store.defaultCategory() : CategoryTaxonomy.OUTROS
        );

        String ean = notBlank(selected.ean()) ? selected.ean().trim() : null;
        String skuCanonical = deduplicator.computeCanonicalSku(ean, title);
        Instant now = clock.instant();
        boolean inStock = selected.stockQty() == null || selected.stockQty() > 0;
        String contentHash = normalizer.computeContentHash(
                RetailerId.LOMADEE, externalId, pricing.currentPrice(), null, inStock);

        return Optional.of(new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.LOMADEE,
                mode == DataSourceMode.SANDBOX ? "LOMADEE_SANDBOX" : "LOMADEE_API_V3",
                mode,
                externalId,
                ean,
                skuCanonical,
                title,
                rawProductUrl,
                urlAffiliate,
                imageUrl,
                pricing,
                null,
                new UnifiedOffer.Category(categoryRaw.isEmpty() ? null : categoryRaw, canonicalCategory),
                null,
                new UnifiedOffer.Seller(store.organizationId(), store.displayName(), true, "VERIFIED_PARTNER"),
                new UnifiedOffer.Shipping(false, null, "RETAILER_DELIVERY"),
                new UnifiedOffer.Stock(inStock, selected.stockQty()),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(12 * 3600L)),
                contentHash
        ));
    }

    private SelectedOption selectBestOption(LomadeeDtos.ProductItem item, BigDecimal minDiscountPct) {
        if (item.options() == null || item.options().isEmpty()) {
            return null;
        }
        SelectedOption best = null;
        for (LomadeeDtos.ProductOption opt : item.options()) {
            if (opt == null || Boolean.FALSE.equals(opt.available())) {
                continue;
            }
            Integer stockQty = extractStock(opt.stocks());
            if (stockQty != null && stockQty <= 0) {
                continue;
            }
            if (opt.pricing() == null || opt.pricing().isEmpty()) {
                continue;
            }
            LomadeeDtos.PricingItem p = opt.pricing().get(0);
            if (p == null || p.price() == null || p.price().signum() <= 0 || p.listPrice() == null) {
                continue;
            }
            if (p.listPrice().compareTo(p.price()) <= 0) {
                continue;
            }
            BigDecimal discountPct = ONE_HUNDRED.multiply(
                    BigDecimal.ONE.subtract(p.price().divide(p.listPrice(), 6, RoundingMode.HALF_UP))
            );
            if (discountPct.compareTo(minDiscountPct) < 0 || discountPct.compareTo(MAX_REALISTIC_DISCOUNT) > 0) {
                continue;
            }
            if (best == null || discountPct.compareTo(best.discountPct()) > 0) {
                best = new SelectedOption(opt, opt.id(), opt.name(), opt.ean(),
                        p.price(), p.listPrice(), discountPct, stockQty);
            }
        }
        return best;
    }

    private static Integer extractStock(List<LomadeeDtos.StockItem> stocks) {
        if (stocks == null || stocks.isEmpty()) {
            return null;
        }
        int total = 0;
        boolean found = false;
        for (LomadeeDtos.StockItem s : stocks) {
            if (s != null && s.value() != null) {
                total += Math.max(0, s.value());
                found = true;
            }
        }
        return found ? total : null;
    }

    private String resolveImageUrl(LomadeeDtos.ProductItem item, LomadeeDtos.ProductOption option) {
        List<LomadeeDtos.ImageItem> candidates = new ArrayList<>();
        if (item.images() != null) {
            candidates.addAll(item.images());
        }
        if (option != null && option.images() != null) {
            candidates.addAll(option.images());
        }
        for (LomadeeDtos.ImageItem img : candidates) {
            if (img == null || !notBlank(img.url())) {
                continue;
            }
            String raw = img.url().trim();
            if (raw.regionMatches(true, 0, "http://", 0, 7)) {
                raw = "https://" + raw.substring(7);
            }
            try {
                String clean = sanitizeExternalUrl(raw);
                if (clean != null && clean.startsWith("https://")) {
                    return clean;
                }
            } catch (Exception ignored) {
                // Ignora URL de imagem inválida
            }
        }
        return null;
    }

    private String resolveRawCategory(LomadeeDtos.ProductItem item) {
        if (item.categories() == null || item.categories().isEmpty()) {
            return "";
        }
        for (LomadeeDtos.CategoryItem cat : item.categories()) {
            if (cat != null && notBlank(cat.name()) && !"commerce_retail".equalsIgnoreCase(cat.name())) {
                return cat.name().trim();
            }
        }
        return "";
    }

    private Optional<LomadeeStoreWhitelistLoader.LomadeeStoreEntry> findStoreByOrgId(String orgId) {
        if (!notBlank(orgId)) {
            return Optional.empty();
        }
        return whitelistLoader.loadAll().stream()
                .filter(s -> orgId.equalsIgnoreCase(s.organizationId()))
                .findFirst();
    }

    @Override
    protected List<UnifiedOffer> executeSandboxSearch(SearchCriteria criteria) {
        Instant now = clock.instant();
        BigDecimal price = new BigDecimal("299.90");
        BigDecimal orig = new BigDecimal("499.90");
        UnifiedOffer.Pricing pricing = normalizer.buildPricing(price, orig, "BRL", null, null, false);
        UnifiedOffer offer = new UnifiedOffer(
                UUID.randomUUID().toString(),
                RetailerId.LOMADEE,
                "LOMADEE_SANDBOX",
                DataSourceMode.SANDBOX,
                "SANDBOX-promofarma:1001",
                null,
                "SANDBOX-LOMADEE-1001",
                "[SANDBOX] Protetor Solar Facial 50g - PromoFarma",
                "https://www.promofarma.com.br/protetor-solar-sandbox/p",
                "https://lmdee.link/deep/acho-ofertas?url=https%3A%2F%2Fwww.promofarma.com.br%2Fprotetor-solar-sandbox%2Fp&mdasc=acho_promofarma",
                "https://www.promofarma.com.br/arquivos/ids/sandbox.jpg",
                pricing,
                null,
                new UnifiedOffer.Category("beauty", "beleza"),
                null,
                new UnifiedOffer.Seller("6d69265c-6b83-4ff4-916f-95a75057947d", "PromoFarma", true, "VERIFIED_PARTNER"),
                new UnifiedOffer.Shipping(false, null, "RETAILER_DELIVERY"),
                new UnifiedOffer.Stock(true, 10),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(12 * 3600L)),
                normalizer.computeContentHash(RetailerId.LOMADEE, "SANDBOX-promofarma:1001", price, null, true)
        );
        return List.of(offer);
    }

    @Override
    protected Optional<UnifiedOffer> executeSandboxGetOffer(String externalId) {
        return executeSandboxSearch(new SearchCriteria("", null, null, null, Set.of(RetailerId.LOMADEE), true, 1, 10))
                .stream().findFirst();
    }

    private record SelectedOption(
            LomadeeDtos.ProductOption option,
            String optionId,
            String optionName,
            String ean,
            BigDecimal price,
            BigDecimal listPrice,
            BigDecimal discountPct,
            Integer stockQty
    ) {
    }
}
