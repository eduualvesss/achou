package com.ecommerce.catalogo.integration.filter;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.integration.connector.impl.AmazonConnector;
import com.ecommerce.catalogo.integration.connector.impl.MercadoLivreConnector;
import com.ecommerce.catalogo.integration.connector.impl.ShopeeConnector;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.ecommerce.catalogo.integration.model.UnifiedOffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cliente HTTP responsável pelo envio de lotes normalizados para a API de Filtros
 * (POST /api/v1/filter/offers:evaluate-batch), com headers de idempotência, correlação,
 * retry curto para cold start e degradação graciosa.
 */
@Component
public class FilterServiceClient {

    public static final String EVALUATE_BATCH_PATH = "/api/v1/filter/offers:evaluate-batch";
    private static final long RETRY_DELAY_MS = 2000L;
    private static final int MAX_BATCH_CHUNK_SIZE = 200;
    private static final Pattern ASIN_IN_PATH = Pattern.compile("(?i)(?:/dp/|/gp/product/|/gp/aw/d/|/product/)([A-Z0-9]{10})");
    private static final Pattern RAW_ASIN = Pattern.compile("^[A-Za-z0-9]{10}$");

    private static final Logger log = LoggerFactory.getLogger(FilterServiceClient.class);

    private final IntegrationProperties properties;
    private final RestClient restClient;
    private final Clock clock;
    private final String applicationName;
    private final AmazonConnector amazonConnector;
    private final ShopeeConnector shopeeConnector;
    private final MercadoLivreConnector mercadoLivreConnector;

    public FilterServiceClient(
            IntegrationProperties properties,
            RestClient.Builder restClientBuilder,
            Clock clock,
            String applicationName
    ) {
        this(properties, restClientBuilder, clock, applicationName,
                (AmazonConnector) null, (ShopeeConnector) null, (MercadoLivreConnector) null);
    }

    @Autowired
    public FilterServiceClient(
            IntegrationProperties properties,
            @Qualifier("filterApiRestClientBuilder") RestClient.Builder restClientBuilder,
            Clock clock,
            @Value("${spring.application.name:catalogo-promocoes}") String applicationName,
            ObjectProvider<AmazonConnector> amazonConnectorProvider,
            ObjectProvider<ShopeeConnector> shopeeConnectorProvider,
            ObjectProvider<MercadoLivreConnector> mercadoLivreConnectorProvider
    ) {
        this(properties, restClientBuilder, clock, applicationName,
                amazonConnectorProvider != null ? amazonConnectorProvider.getIfAvailable() : null,
                shopeeConnectorProvider != null ? shopeeConnectorProvider.getIfAvailable() : null,
                mercadoLivreConnectorProvider != null ? mercadoLivreConnectorProvider.getIfAvailable() : null);
    }

    private FilterServiceClient(
            IntegrationProperties properties,
            RestClient.Builder restClientBuilder,
            Clock clock,
            String applicationName,
            AmazonConnector amazonConnector,
            ShopeeConnector shopeeConnector,
            MercadoLivreConnector mercadoLivreConnector
    ) {
        this.properties = properties;
        this.clock = clock;
        this.applicationName = applicationName;
        this.amazonConnector = amazonConnector;
        this.shopeeConnector = shopeeConnector;
        this.mercadoLivreConnector = mercadoLivreConnector;
        this.restClient = restClientBuilder.build();
    }

    public FilterDispatchOutcome dispatchBatch(List<UnifiedOffer> offers, String correlationId) {
        return dispatchBatch(offers, correlationId, false);
    }

    public FilterDispatchOutcome dispatchBatch(List<UnifiedOffer> offers, String correlationId, boolean fullStoreSync) {
        IntegrationProperties.FilterApi cfg = properties.getFilterApi();
        if (!cfg.isEnabled()) {
            return new FilterDispatchOutcome("SKIPPED_DISABLED", null, 0, null, null, null, null);
        }
        if (offers == null || offers.isEmpty()) {
            return new FilterDispatchOutcome("SKIPPED_EMPTY_OR_ALREADY_SEEN", null, 0, 0, 0, null, null);
        }

        String corrId = (correlationId == null || correlationId.isBlank()) ? UUID.randomUUID().toString() : correlationId;
        List<UnifiedOffer> eligibleOffers = enforceRetailerAffiliateGuards(offers, corrId);
        if (eligibleOffers.isEmpty()) {
            return new FilterDispatchOutcome(
                    "SKIPPED_EMPTY_OR_ALREADY_SEEN",
                    null,
                    0,
                    0,
                    0,
                    "Nenhuma oferta elegivel apos validacao de links de afiliado",
                    null
            );
        }

        List<BatchChunk> chunks = partitionIntoSafeChunks(eligibleOffers, fullStoreSync, MAX_BATCH_CHUNK_SIZE);
        String firstBatchId = null;
        int totalSent = 0;
        int totalApproved = 0;
        int totalRejected = 0;
        List<FilterBatchResponse.OfferEvaluationResult> allResults = new ArrayList<>();
        FilterBatchResponse lastResponse = null;

        for (BatchChunk chunk : chunks) {
            FilterDispatchOutcome singleOutcome = sendSingleChunk(chunk.offers(), corrId, chunk.fullStoreSync());
            if (!"SENT".equals(singleOutcome.status())) {
                return singleOutcome;
            }
            if (firstBatchId == null) {
                firstBatchId = singleOutcome.batchId();
            }
            totalSent += singleOutcome.sentOffersCount();
            if (singleOutcome.approvedCount() != null) {
                totalApproved += singleOutcome.approvedCount();
            }
            if (singleOutcome.rejectedCount() != null) {
                totalRejected += singleOutcome.rejectedCount();
            }
            if (singleOutcome.filterResponse() != null) {
                lastResponse = singleOutcome.filterResponse();
                if (singleOutcome.filterResponse().results() != null) {
                    allResults.addAll(singleOutcome.filterResponse().results());
                }
            }
        }

        FilterBatchResponse mergedResponse = chunks.size() == 1
                ? lastResponse
                : new FilterBatchResponse(
                        firstBatchId,
                        lastResponse != null ? lastResponse.processedAt() : clock.instant(),
                        new FilterBatchResponse.Summary(totalSent, totalApproved, totalRejected),
                        allResults
                );

        return new FilterDispatchOutcome(
                "SENT",
                firstBatchId,
                totalSent,
                totalApproved,
                totalRejected,
                null,
                mergedResponse
        );
    }

    private FilterDispatchOutcome sendSingleChunk(List<UnifiedOffer> chunkOffers, String corrId, boolean fullStoreSync) {
        IntegrationProperties.FilterApi cfg = properties.getFilterApi();
        String batchId = UUID.randomUUID().toString();
        FilterBatchRequest requestPayload = new FilterBatchRequest(
                batchId,
                clock.instant(),
                applicationName,
                chunkOffers,
                fullStoreSync
        );

        int maxAttempts = Math.max(1, cfg.getRetryMaxAttempts());
        Exception lastEx = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                RestClient.RequestBodySpec req = restClient.post()
                        .uri(cfg.getBaseUrl() + EVALUATE_BATCH_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Idempotency-Key", batchId)
                        .header("X-Correlation-Id", corrId);

                if (cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
                    req.header("X-Internal-Api-Key", cfg.getApiKey());
                }

                FilterBatchResponse response = req.body(requestPayload)
                        .retrieve()
                        .body(FilterBatchResponse.class);

                int approved = response != null && response.summary() != null ? response.summary().approved() : 0;
                int rejected = response != null && response.summary() != null ? response.summary().rejected() : 0;

                return new FilterDispatchOutcome(
                        "SENT",
                        batchId,
                        chunkOffers.size(),
                        approved,
                        rejected,
                        null,
                        response
                );
            } catch (Exception ex) {
                lastEx = ex;
                if (attempt < maxAttempts && isTransientFailure(ex)) {
                    log.info("Tentativa {}/{} para API de Filtros falhou por erro transitorio ({}); aguardando {}ms",
                            attempt, maxAttempts, ex.getMessage(), RETRY_DELAY_MS);
                    try {
                        Thread.sleep(RETRY_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    break;
                }
            }
        }

        log.warn("[correlationId={}] Falha ao enviar lote {} para API de Filtros ({}): {}",
                corrId, batchId, cfg.getBaseUrl(), lastEx != null ? lastEx.getMessage() : "erro desconhecido");
        return new FilterDispatchOutcome(
                "FAILED_DEGRADED",
                batchId,
                chunkOffers.size(),
                null,
                null,
                lastEx != null ? lastEx.getMessage() : "erro desconhecido",
                null
        );
    }

    private List<UnifiedOffer> enforceRetailerAffiliateGuards(List<UnifiedOffer> offers, String correlationId) {
        List<UnifiedOffer> safeOffers = new ArrayList<>(offers.size());
        for (UnifiedOffer offer : offers) {
            if (offer == null) {
                continue;
            }
            if (offer.retailer() == RetailerId.SHOPEE) {
                Optional<UnifiedOffer> enforcedShopee = enforceSingleShopeeOffer(offer);
                if (enforcedShopee.isPresent()) {
                    safeOffers.add(enforcedShopee.get());
                } else {
                    log.warn("[correlationId={}] Oferta Shopee externalId={} excluida do envio a api-filtros: urlAffiliate invalida ou fora dos hosts afiliados Shopee permitidos",
                            correlationId, offer.externalId());
                }
                continue;
            }
            if (offer.retailer() == RetailerId.MERCADO_LIVRE) {
                Optional<UnifiedOffer> enforcedMl = enforceSingleMercadoLivreOffer(offer);
                if (enforcedMl.isPresent()) {
                    safeOffers.add(enforcedMl.get());
                } else {
                    log.warn("[correlationId={}] Oferta Mercado Livre externalId={} excluida do envio a api-filtros: urlAffiliate sem rastreamento valido (meli.la ou matt_tool + matt_word)",
                            correlationId, offer.externalId());
                }
                continue;
            }
            if (offer.retailer() != RetailerId.AMAZON) {
                safeOffers.add(offer);
                continue;
            }
            Optional<UnifiedOffer> enforced = enforceSingleAmazonOffer(offer);
            if (enforced.isPresent()) {
                safeOffers.add(enforced.get());
            } else {
                log.warn("[correlationId={}] Oferta Amazon externalId={} excluida do envio a api-filtros: urlAffiliate sem tag SiteStripe valida",
                        correlationId, offer.externalId());
            }
        }
        return safeOffers;
    }

    private Optional<UnifiedOffer> enforceSingleShopeeOffer(UnifiedOffer offer) {
        if (shopeeConnector != null) {
            return shopeeConnector.enforceAffiliateUrl(offer);
        }
        String configuredAffiliateId = resolveConfiguredShopeeAffiliateId();
        if (ShopeeConnector.isValidShopeeAffiliateUrl(offer.urlAffiliate(), configuredAffiliateId)) {
            return Optional.of(offer);
        }
        if (configuredAffiliateId == null || !ShopeeConnector.isValidShopeeProductUrl(offer.urlOriginal())) {
            return Optional.empty();
        }
        String currentAff = offer.urlAffiliate();
        boolean hasFakeUtm = currentAff != null
                && currentAff.toLowerCase(Locale.ROOT).contains("utm_source=shopee_affiliate");
        boolean canAutoRebuild = !hasFakeUtm && (currentAff == null || currentAff.isBlank()
                || ShopeeConnector.isValidShopeeProductUrl(currentAff)
                || ShopeeConnector.isShopeeUniversalAffiliateUrl(currentAff));
        if (!canAutoRebuild) {
            return Optional.empty();
        }
        String rebuilt = ShopeeConnector.buildUniversalAffiliateUrl(
                offer.urlOriginal(),
                configuredAffiliateId,
                ShopeeConnector.sanitizeSubId(properties.getRetailers().getShopee().getSubId())
        );
        if (!ShopeeConnector.isValidShopeeAffiliateUrl(rebuilt, configuredAffiliateId)) {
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

    private String resolveConfiguredShopeeAffiliateId() {
        String raw = properties.getRetailers().getShopee().getAffiliateId();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.matches("^\\d{5,20}$") ? trimmed : null;
    }

    private Optional<UnifiedOffer> enforceSingleMercadoLivreOffer(UnifiedOffer offer) {
        if (mercadoLivreConnector != null) {
            return mercadoLivreConnector.enforceAffiliateUrl(offer);
        }
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        String expectedTool = cfg.getAffiliateTool() != null && !cfg.getAffiliateTool().isBlank()
                ? cfg.getAffiliateTool().trim() : null;
        String expectedWord = cfg.getAffiliateWord() != null && !cfg.getAffiliateWord().isBlank()
                ? cfg.getAffiliateWord().trim() : null;
        if (MercadoLivreConnector.isValidMercadoLivreAffiliateUrl(offer.urlAffiliate(), expectedTool, expectedWord)) {
            return Optional.of(offer);
        }
        if (expectedTool == null || expectedWord == null
                || !MercadoLivreConnector.isValidMercadoLivreProductUrl(offer.urlOriginal())) {
            return Optional.empty();
        }
        String sep = offer.urlOriginal().contains("?") ? "&" : "?";
        String rebuilt = offer.urlOriginal().trim()
                + sep + "matt_tool=" + URLEncoder.encode(expectedTool, StandardCharsets.UTF_8)
                + "&matt_word=" + URLEncoder.encode(expectedWord, StandardCharsets.UTF_8);
        return Optional.of(new UnifiedOffer(
                offer.internalId(), offer.retailer(), offer.connectorSource(), offer.dataSourceMode(),
                offer.externalId(), offer.eanGtin(), offer.skuCanonical(), offer.title(),
                offer.urlOriginal(), rebuilt, offer.imageUrl(), offer.pricing(), offer.coupon(),
                offer.category(), offer.rating(), offer.seller(), offer.shipping(), offer.stock(),
                offer.timestamps(), offer.contentHash()
        ));
    }

    private Optional<UnifiedOffer> enforceSingleAmazonOffer(UnifiedOffer offer) {
        String partnerTag = resolveConfiguredAmazonPartnerTag();
        if (partnerTag == null) {
            return Optional.empty();
        }
        if (amazonConnector != null) {
            return amazonConnector.enforceSiteStripeAffiliateUrl(offer);
        }
        if (hasValidAmazonTag(offer.urlAffiliate(), partnerTag)) {
            return Optional.of(offer);
        }
        String candidate = firstValidAmazonUrlOrAsin(offer);
        if (candidate == null) {
            return Optional.empty();
        }
        String rebuilt = buildFallbackSiteStripeUrl(candidate, partnerTag);
        if (!hasValidAmazonTag(rebuilt, partnerTag)) {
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

    private String resolveConfiguredAmazonPartnerTag() {
        String raw = properties.getRetailers().getAmazon().getPartnerTag();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    private static boolean hasValidAmazonTag(String rawUrl, String expectedTag) {
        if (rawUrl == null || rawUrl.isBlank() || expectedTag == null || expectedTag.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                return false;
            }
            if (uri.getRawUserInfo() != null || host == null || AbstractRetailerConnector.isBlockedSsrfHost(host)) {
                return false;
            }
            String normHost = host.toLowerCase(Locale.ROOT);
            if (!"amazon.com.br".equals(normHost) && !"www.amazon.com.br".equals(normHost)) {
                return false;
            }
            String query = uri.getRawQuery();
            if (query == null || query.isBlank()) {
                return false;
            }
            for (String param : query.split("&")) {
                int eq = param.indexOf('=');
                if (eq > 0 && "tag".equals(param.substring(0, eq))) {
                    String val = URLDecoder.decode(param.substring(eq + 1), StandardCharsets.UTF_8).trim();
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

    private static String firstValidAmazonUrlOrAsin(UnifiedOffer offer) {
        for (String url : new String[]{offer.urlAffiliate(), offer.urlOriginal()}) {
            if (isAmazonBrazilWebUrl(url)) {
                return url.trim();
            }
        }
        if (offer.externalId() != null) {
            String ext = offer.externalId().trim();
            if (RAW_ASIN.matcher(ext).matches() && ext.chars().anyMatch(Character::isDigit)) {
                return "https://www.amazon.com.br/dp/" + ext.toUpperCase(Locale.ROOT);
            }
            Matcher m = ASIN_IN_PATH.matcher(ext);
            if (m.find()) {
                return "https://www.amazon.com.br/dp/" + m.group(1).toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static boolean isAmazonBrazilWebUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                return false;
            }
            if (uri.getRawUserInfo() != null || host == null || AbstractRetailerConnector.isBlockedSsrfHost(host)) {
                return false;
            }
            String normHost = host.toLowerCase(Locale.ROOT);
            return "amazon.com.br".equals(normHost) || "www.amazon.com.br".equals(normHost);
        } catch (Exception ex) {
            return false;
        }
    }

    private static String buildFallbackSiteStripeUrl(String sourceUrl, String partnerTag) {
        String encodedTag = URLEncoder.encode(partnerTag, StandardCharsets.UTF_8);
        Matcher asinMatcher = ASIN_IN_PATH.matcher(sourceUrl);
        if (asinMatcher.find()) {
            return "https://www.amazon.com.br/dp/" + asinMatcher.group(1).toUpperCase(Locale.ROOT)
                    + "?tag=" + encodedTag + "&linkCode=ll1&language=pt_BR";
        }
        String out = sourceUrl;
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

    private static List<BatchChunk> partitionIntoSafeChunks(
            List<UnifiedOffer> offers,
            boolean fullStoreSync,
            int maxChunkSize
    ) {
        if (offers.size() <= maxChunkSize) {
            return List.of(new BatchChunk(offers, fullStoreSync));
        }
        Map<RetailerId, List<UnifiedOffer>> byStore = new LinkedHashMap<>();
        for (UnifiedOffer offer : offers) {
            byStore.computeIfAbsent(offer.retailer(), k -> new ArrayList<>()).add(offer);
        }
        List<BatchChunk> chunks = new ArrayList<>();
        List<UnifiedOffer> current = new ArrayList<>(maxChunkSize);
        for (List<UnifiedOffer> storeOffers : byStore.values()) {
            if (storeOffers.size() > maxChunkSize) {
                if (!current.isEmpty()) {
                    chunks.add(new BatchChunk(List.copyOf(current), fullStoreSync));
                    current.clear();
                }
                for (int i = 0; i < storeOffers.size(); i += maxChunkSize) {
                    int end = Math.min(storeOffers.size(), i + maxChunkSize);
                    chunks.add(new BatchChunk(storeOffers.subList(i, end), false));
                }
                continue;
            }
            if (current.size() + storeOffers.size() > maxChunkSize && !current.isEmpty()) {
                chunks.add(new BatchChunk(List.copyOf(current), fullStoreSync));
                current.clear();
            }
            current.addAll(storeOffers);
        }
        if (!current.isEmpty()) {
            chunks.add(new BatchChunk(List.copyOf(current), fullStoreSync));
        }
        return chunks;
    }

    private record BatchChunk(List<UnifiedOffer> offers, boolean fullStoreSync) {
    }

    private static boolean isTransientFailure(Exception ex) {
        if (ex instanceof ResourceAccessException) {
            return true;
        }
        if (ex instanceof HttpServerErrorException serverEx) {
            int code = serverEx.getStatusCode().value();
            return code == 502 || code == 503 || code == 504;
        }
        return false;
    }
}
