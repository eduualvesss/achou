package com.ecommerce.catalogo.integration.service;

import com.ecommerce.catalogo.controller.dto.AmazonSiteStripeOfferRequest;
import com.ecommerce.catalogo.controller.dto.MercadoLivreAffiliateOfferRequest;
import com.ecommerce.catalogo.controller.dto.ShopeeAffiliateOfferRequest;
import com.ecommerce.catalogo.exception.RecursoNaoEncontradoException;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.ConnectorRegistry;
import com.ecommerce.catalogo.integration.connector.RetailerConnector;
import com.ecommerce.catalogo.integration.connector.impl.AmazonConnector;
import com.ecommerce.catalogo.integration.connector.impl.MercadoLivreConnector;
import com.ecommerce.catalogo.integration.connector.impl.ShopeeConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.filter.FilterDispatchOutcome;
import com.ecommerce.catalogo.integration.filter.FilterServiceClient;
import com.ecommerce.catalogo.integration.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Orquestrador paralelo da API de Busca: consulta conectores habilitados simultaneamente,
 * isola falhas parciais (uma loja falhando nunca derruba a busca), deduplica e despacha à API de Filtros.
 */
@Service
public class OfferSearchOrchestratorService {

    private static final Logger log = LoggerFactory.getLogger(OfferSearchOrchestratorService.class);

    private final ConnectorRegistry connectorRegistry;
    private final OfferDeduplicator deduplicator;
    private final FilterServiceClient filterServiceClient;
    private final ExecutorService executorService;
    private final Clock clock;
    private final IntegrationProperties integrationProperties;

    public OfferSearchOrchestratorService(
            ConnectorRegistry connectorRegistry,
            OfferDeduplicator deduplicator,
            FilterServiceClient filterServiceClient,
            ExecutorService connectorSearchExecutor,
            Clock clock
    ) {
        this(connectorRegistry, deduplicator, filterServiceClient, connectorSearchExecutor, clock, new IntegrationProperties());
    }

    @Autowired
    public OfferSearchOrchestratorService(
            ConnectorRegistry connectorRegistry,
            OfferDeduplicator deduplicator,
            FilterServiceClient filterServiceClient,
            ExecutorService connectorSearchExecutor,
            Clock clock,
            IntegrationProperties integrationProperties
    ) {
        this.connectorRegistry = connectorRegistry;
        this.deduplicator = deduplicator;
        this.filterServiceClient = filterServiceClient;
        this.executorService = connectorSearchExecutor;
        this.clock = clock;
        this.integrationProperties = integrationProperties != null ? integrationProperties : new IntegrationProperties();
    }

    public AggregatedSearchResponse searchAcrossRetailers(SearchCriteria criteria, boolean dispatchToFilter) {
        return searchAcrossRetailers(criteria, dispatchToFilter, false);
    }

    public AggregatedSearchResponse searchAcrossRetailers(SearchCriteria criteria, boolean dispatchToFilter, boolean forceRefresh) {
        String correlationId = UUID.randomUUID().toString();
        List<RetailerConnector> targets = connectorRegistry.listEnabled(criteria.retailers());

        List<CompletableFuture<ConnectorTaskResult>> futures = targets.stream()
                .map(connector -> CompletableFuture.supplyAsync(() -> executeSingleConnector(connector, criteria), executorService)
                        .orTimeout(25, TimeUnit.SECONDS)
                        .exceptionally(ex -> new ConnectorTaskResult(
                                new AggregatedSearchResponse.StoreExecutionStatus(
                                        connector.getRetailerId(),
                                        "FAILED",
                                        connector.isSandboxMode() ? DataSourceMode.SANDBOX : DataSourceMode.REAL,
                                        0,
                                        0L,
                                        ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage()
                                ),
                                List.of()
                        )))
                .toList();

        List<AggregatedSearchResponse.StoreExecutionStatus> storeStatuses = new ArrayList<>();
        List<UnifiedOffer> rawOffers = new ArrayList<>();

        for (CompletableFuture<ConnectorTaskResult> future : futures) {
            ConnectorTaskResult res = future.join();
            storeStatuses.add(res.status());
            rawOffers.addAll(res.offers());
        }

        OfferDeduplicator.DeduplicationResult dedup = deduplicator.deduplicate(rawOffers, criteria.deduplicateCrossStore());
        List<UnifiedOffer> finalOffers = dedup.offers();
        boolean sandboxIncluded = finalOffers.stream().anyMatch(o -> o.dataSourceMode() == DataSourceMode.SANDBOX);

        FilterDispatchOutcome dispatchOutcome = null;
        if (dispatchToFilter) {
            boolean isFullUnfilteredSync = forceRefresh
                    && (criteria.keyword() == null || criteria.keyword().isBlank())
                    && (criteria.category() == null || criteria.category().isBlank())
                    && criteria.maxPriceBrl() == null;
            int shopeeWeight = Math.max(1, integrationProperties.getRetailers().getShopee().getRoundRobinWeight());
            List<UnifiedOffer> toDispatch = forceRefresh
                    ? interleaveByRetailer(finalOffers, 500, shopeeWeight)
                    : deduplicator.filterUnseenForDispatch(finalOffers);
            dispatchOutcome = filterServiceClient.dispatchBatch(toDispatch, correlationId, isFullUnfilteredSync);
            if (!forceRefresh
                    && !"SENT".equals(dispatchOutcome.status())
                    && !"SKIPPED_EMPTY_OR_ALREADY_SEEN".equals(dispatchOutcome.status())) {
                deduplicator.unmarkDispatched(toDispatch);
            }
        }

        return new AggregatedSearchResponse(
                correlationId,
                clock.instant(),
                sandboxIncluded,
                finalOffers.size(),
                new AggregatedSearchResponse.DeduplicationSummary(
                        dedup.totalRawOffers(),
                        dedup.intraStoreDuplicatesRemoved(),
                        dedup.crossStoreGroupsMatched(),
                        dedup.crossStoreDuplicatesCollapsed()
                ),
                storeStatuses,
                dispatchOutcome,
                finalOffers
        );
    }

    public UnifiedOffer getSingleOffer(RetailerId retailerId, String externalId) {
        RetailerConnector connector = connectorRegistry.getRequired(retailerId);
        return connector.getOffer(externalId)
                .orElseThrow(() -> new RecursoNaoEncontradoException(
                        "Oferta " + externalId + " não encontrada na loja " + retailerId));
    }

    public Map<String, Object> buildAmazonSiteStripeLinks(String termo) {
        AmazonConnector amazon = requireAmazonConnector();
        String safeTermo = termo == null ? "" : termo.trim();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("retailer", RetailerId.AMAZON.name());
        resp.put("partnerTag", amazon.getEffectivePartnerTag());
        resp.put("termo", safeTermo);
        resp.put("searchUrl", amazon.buildSiteStripeSearchUrl(safeTermo));
        resp.put("dealsUrl", amazon.buildSiteStripeDealsUrl());
        resp.put("bestSellersUrl", amazon.buildSiteStripeBestSellersUrl());
        resp.put("shareEnabled", true);
        return resp;
    }

    public Map<String, Object> submitAmazonSiteStripeOffer(AmazonSiteStripeOfferRequest req) {
        AmazonConnector amazon = requireAmazonConnector();
        String correlationId = UUID.randomUUID().toString();
        UnifiedOffer offer = amazon.buildSiteStripeOffer(req);
        boolean dispatch = req.sendToFilter() == null || req.sendToFilter();
        FilterDispatchOutcome outcome = dispatch
                ? filterServiceClient.dispatchBatch(List.of(offer), correlationId)
                : new FilterDispatchOutcome("SKIPPED_BY_REQUEST", null, 0, null, null, null, null);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("correlationId", correlationId);
        resp.put("partnerTag", amazon.getEffectivePartnerTag());
        resp.put("shareEnabled", true);
        resp.put("offer", offer);
        resp.put("filterDispatch", outcome);
        return resp;
    }

    private AmazonConnector requireAmazonConnector() {
        RetailerConnector connector = connectorRegistry.getRequired(RetailerId.AMAZON);
        if (connector instanceof AmazonConnector amz) {
            return amz;
        }
        throw new RegraDeNegocioException("Conector Amazon não disponível");
    }

    public Map<String, Object> buildShopeeSearchLinks(String termo) {
        ShopeeConnector shopee = requireShopeeConnector();
        String safeTermo = termo == null ? "" : termo.trim();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("retailer", RetailerId.SHOPEE.name());
        resp.put("termo", safeTermo);
        resp.put("searchUrl", shopee.buildSiteStripeSearchUrl(safeTermo));
        resp.put("flashSaleUrl", shopee.buildSiteStripeFlashSaleUrl());
        resp.put("couponsUrl", shopee.buildSiteStripeCouponsUrl());
        resp.put("officialStoreUrl", shopee.buildSiteStripeOfficialStoreUrl());
        resp.put("dailyDealsUrl", shopee.buildSiteStripeDailyDealsUrl());
        resp.put("affiliatePortalUrl", ShopeeConnector.AFFILIATE_CUSTOM_LINK_PORTAL_URL);
        resp.put("affiliateAttributionIncluded", shopee.hasAffiliateId());
        resp.put("shareEnabled", shopee.hasAffiliateId());
        resp.put("allowedAffiliateDomains", List.of("s.shopee.com.br", "shope.ee", "shp.ee"));
        resp.put("recommendedSubId", shopee.getEffectiveSubId());
        resp.put("openApiConfigured", shopee.hasOpenApiCredentials());
        return resp;
    }

    public Map<String, Object> submitShopeeManualOffer(ShopeeAffiliateOfferRequest req) {
        ShopeeConnector shopee = requireShopeeConnector();
        String correlationId = UUID.randomUUID().toString();
        UnifiedOffer offer = shopee.buildCuratedOffer(req);
        boolean dispatch = req.sendToFilter() == null || req.sendToFilter();
        FilterDispatchOutcome outcome = dispatch
                ? filterServiceClient.dispatchBatch(List.of(offer), correlationId)
                : new FilterDispatchOutcome("SKIPPED_BY_REQUEST", null, 0, null, null, null, null);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("correlationId", correlationId);
        resp.put("retailer", RetailerId.SHOPEE.name());
        resp.put("offer", offer);
        resp.put("filterDispatch", outcome);
        return resp;
    }

    public Map<String, Object> submitShopeeManualBatch(List<ShopeeAffiliateOfferRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw new RegraDeNegocioException("Lista de ofertas Shopee vazia");
        }
        if (requests.size() > 100) {
            throw new RegraDeNegocioException("Lote Shopee excede o máximo de 100 itens");
        }
        ShopeeConnector shopee = requireShopeeConnector();
        String correlationId = UUID.randomUUID().toString();
        List<UnifiedOffer> acceptedOffers = new ArrayList<>();
        List<ShopeeAffiliateOfferRequest> acceptedRequests = new ArrayList<>();
        List<Map<String, Object>> rejectedItems = new ArrayList<>();

        for (int i = 0; i < requests.size(); i++) {
            ShopeeAffiliateOfferRequest req = requests.get(i);
            String reason = validateShopeeCuratedQuality(req);
            if (reason != null) {
                rejectedItems.add(Map.of(
                        "index", i,
                        "externalId", req != null && req.externalId() != null ? req.externalId() : "",
                        "title", req != null && req.title() != null ? req.title() : "",
                        "reason", reason
                ));
                continue;
            }
            try {
                UnifiedOffer offer = shopee.buildCuratedOffer(req);
                acceptedOffers.add(offer);
                acceptedRequests.add(req);
            } catch (RegraDeNegocioException ex) {
                rejectedItems.add(Map.of(
                        "index", i,
                        "externalId", req.externalId() != null ? req.externalId() : "",
                        "title", req.title() != null ? req.title() : "",
                        "reason", ex.getMessage()
                ));
            }
        }

        if (!acceptedRequests.isEmpty()) {
            shopee.registerRuntimeOffers(acceptedRequests);
        }

        FilterDispatchOutcome outcome = acceptedOffers.isEmpty()
                ? new FilterDispatchOutcome("SKIPPED_EMPTY", null, 0, null, null, null, null)
                : filterServiceClient.dispatchBatch(acceptedOffers, correlationId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("correlationId", correlationId);
        resp.put("totalReceived", requests.size());
        resp.put("accepted", acceptedOffers.size());
        resp.put("rejected", rejectedItems.size());
        resp.put("rejectedItems", rejectedItems);
        resp.put("filterDispatch", outcome);
        return resp;
    }

    private static String validateShopeeCuratedQuality(ShopeeAffiliateOfferRequest req) {
        if (req == null) {
            return "PAYLOAD_NULO";
        }
        if (ShopeeConnector.normalizeShopeeImageUrl(req.imageUrl()) == null) {
            return "MISSING_OR_INVALID_IMAGE_URL";
        }
        if (!Boolean.TRUE.equals(req.inStock())) {
            return "OUT_OF_STOCK";
        }
        if (req.currentPrice() == null || req.currentPrice().signum() <= 0
                || req.originalPrice() == null || req.originalPrice().compareTo(req.currentPrice()) <= 0) {
            return "MISSING_OR_INVALID_ORIGINAL_PRICE";
        }
        BigDecimal discountPct = new BigDecimal("100").multiply(
                BigDecimal.ONE.subtract(req.currentPrice().divide(req.originalPrice(), 6, RoundingMode.HALF_UP))
        );
        if (discountPct.compareTo(new BigDecimal("10")) < 0) {
            return "DISCOUNT_BELOW_10PCT";
        }
        if (discountPct.compareTo(new BigDecimal("90")) > 0) {
            return "SUSPECTED_FAKE_DISCOUNT_ABOVE_90PCT";
        }
        return null;
    }

    private ShopeeConnector requireShopeeConnector() {
        RetailerConnector connector = connectorRegistry.getRequired(RetailerId.SHOPEE);
        if (connector instanceof ShopeeConnector shp) {
            return shp;
        }
        throw new RegraDeNegocioException("Conector Shopee não disponível");
    }

    public Map<String, Object> submitMercadoLivreManualOffer(MercadoLivreAffiliateOfferRequest req) {
        MercadoLivreConnector ml = requireMercadoLivreConnector();
        String correlationId = UUID.randomUUID().toString();
        UnifiedOffer offer = ml.buildCuratedOffer(req);
        ml.registerRuntimeOffers(List.of(req));
        boolean dispatch = req.sendToFilter() == null || req.sendToFilter();
        FilterDispatchOutcome outcome = dispatch
                ? filterServiceClient.dispatchBatch(List.of(offer), correlationId)
                : new FilterDispatchOutcome("SKIPPED_BY_REQUEST", null, 0, null, null, null, null);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("correlationId", correlationId);
        resp.put("retailer", RetailerId.MERCADO_LIVRE.name());
        resp.put("offer", offer);
        resp.put("filterDispatch", outcome);
        return resp;
    }

    public Map<String, Object> submitMercadoLivreManualBatch(List<MercadoLivreAffiliateOfferRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw new RegraDeNegocioException("Lista de ofertas Mercado Livre vazia");
        }
        if (requests.size() > 100) {
            throw new RegraDeNegocioException("Lote Mercado Livre excede o máximo de 100 itens");
        }
        MercadoLivreConnector ml = requireMercadoLivreConnector();
        String correlationId = UUID.randomUUID().toString();
        List<UnifiedOffer> acceptedOffers = new ArrayList<>();
        List<MercadoLivreAffiliateOfferRequest> acceptedRequests = new ArrayList<>();
        List<Map<String, Object>> rejectedItems = new ArrayList<>();

        for (int i = 0; i < requests.size(); i++) {
            MercadoLivreAffiliateOfferRequest req = requests.get(i);
            try {
                UnifiedOffer offer = ml.buildCuratedOffer(req);
                acceptedOffers.add(offer);
                acceptedRequests.add(req);
            } catch (RegraDeNegocioException ex) {
                rejectedItems.add(Map.of(
                        "index", i,
                        "externalId", req != null && req.externalId() != null ? req.externalId() : "",
                        "title", req != null && req.title() != null ? req.title() : "",
                        "reason", ex.getMessage()
                ));
            }
        }
        if (!acceptedRequests.isEmpty()) {
            ml.registerRuntimeOffers(acceptedRequests);
        }
        FilterDispatchOutcome outcome = acceptedOffers.isEmpty()
                ? new FilterDispatchOutcome("SKIPPED_EMPTY", null, 0, null, null, null, null)
                : filterServiceClient.dispatchBatch(acceptedOffers, correlationId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("correlationId", correlationId);
        resp.put("totalReceived", requests.size());
        resp.put("accepted", acceptedOffers.size());
        resp.put("rejected", rejectedItems.size());
        resp.put("rejectedItems", rejectedItems);
        resp.put("filterDispatch", outcome);
        return resp;
    }

    private MercadoLivreConnector requireMercadoLivreConnector() {
        RetailerConnector connector = connectorRegistry.getRequired(RetailerId.MERCADO_LIVRE);
        if (connector instanceof MercadoLivreConnector ml) {
            return ml;
        }
        throw new RegraDeNegocioException("Conector Mercado Livre não disponível");
    }

    private ConnectorTaskResult executeSingleConnector(RetailerConnector connector, SearchCriteria criteria) {
        long startNs = System.nanoTime();
        DataSourceMode mode = connector.isSandboxMode() ? DataSourceMode.SANDBOX : DataSourceMode.REAL;
        try {
            List<UnifiedOffer> offers = connector.search(criteria);
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            return new ConnectorTaskResult(
                    new AggregatedSearchResponse.StoreExecutionStatus(
                            connector.getRetailerId(),
                            "SUCCESS",
                            mode,
                            offers.size(),
                            latencyMs,
                            null
                    ),
                    offers
            );
        } catch (ConnectorConfigurationException cfgEx) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            log.info("[{}] Conector pulado por configuração: {}", connector.getRetailerId(), cfgEx.getMessage());
            return new ConnectorTaskResult(
                    new AggregatedSearchResponse.StoreExecutionStatus(
                            connector.getRetailerId(),
                            "SKIPPED_MISSING_CREDENTIALS",
                            mode,
                            0,
                            latencyMs,
                            cfgEx.getMessage()
                    ),
                    List.of()
            );
        } catch (Exception ex) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            log.warn("[{}] Falha parcial isolada ao buscar ofertas ({}ms): {}",
                    connector.getRetailerId(), latencyMs, ex.getMessage());
            return new ConnectorTaskResult(
                    new AggregatedSearchResponse.StoreExecutionStatus(
                            connector.getRetailerId(),
                            "FAILED",
                            mode,
                            0,
                            latencyMs,
                            ex.getMessage()
                    ),
                    List.of()
            );
        }
    }

    /**
     * Intercala ofertas por loja em round-robin para impedir que uma única loja
     * com muitos itens ocupe todo o teto de despacho (500) deixando outras de fora.
     */
    public static List<UnifiedOffer> interleaveByRetailer(List<UnifiedOffer> offers, int maxTotal) {
        return interleaveByRetailer(offers, maxTotal, 1);
    }

    public static List<UnifiedOffer> interleaveByRetailer(List<UnifiedOffer> offers, int maxTotal, int shopeeWeight) {
        if (offers == null || offers.isEmpty() || maxTotal <= 0) {
            return List.of();
        }
        if (offers.size() <= maxTotal) {
            return offers;
        }
        int safeShopeeWeight = Math.max(1, shopeeWeight);
        Map<RetailerId, Deque<UnifiedOffer>> queues = new LinkedHashMap<>();
        for (UnifiedOffer offer : offers) {
            queues.computeIfAbsent(offer.retailer(), k -> new ArrayDeque<>()).addLast(offer);
        }
        Deque<UnifiedOffer> shopeeQueue = queues.get(RetailerId.SHOPEE);
        if (shopeeQueue != null && shopeeQueue.size() > 1) {
            List<UnifiedOffer> sorted = new ArrayList<>(shopeeQueue);
            sorted.sort(Comparator.comparingInt(OfferSearchOrchestratorService::shopeePriorityRank).reversed());
            queues.put(RetailerId.SHOPEE, new ArrayDeque<>(sorted));
        }
        List<UnifiedOffer> result = new ArrayList<>(maxTotal);
        while (result.size() < maxTotal && !queues.isEmpty()) {
            Iterator<Map.Entry<RetailerId, Deque<UnifiedOffer>>> it = queues.entrySet().iterator();
            while (it.hasNext() && result.size() < maxTotal) {
                Map.Entry<RetailerId, Deque<UnifiedOffer>> entry = it.next();
                Deque<UnifiedOffer> q = entry.getValue();
                int take = entry.getKey() == RetailerId.SHOPEE ? safeShopeeWeight : 1;
                for (int i = 0; i < take && !q.isEmpty() && result.size() < maxTotal; i++) {
                    result.add(q.pollFirst());
                }
                if (q.isEmpty()) {
                    it.remove();
                }
            }
        }
        return result;
    }

    private static int shopeePriorityRank(UnifiedOffer offer) {
        int score = 0;
        if (offer.coupon() != null && (offer.coupon().code() != null || offer.coupon().discountValue() != null)) {
            score += 2;
        }
        if (offer.seller() != null && offer.seller().isOfficialStore()) {
            score += 1;
        }
        return score;
    }

    private record ConnectorTaskResult(
            AggregatedSearchResponse.StoreExecutionStatus status,
            List<UnifiedOffer> offers
    ) {
    }
}

