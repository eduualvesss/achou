package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.ecommerce.catalogo.integration.model.SearchCriteria;
import com.ecommerce.catalogo.integration.model.UnifiedOffer;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;

/**
 * Conector hibrido da Americanas:
 * - Com chaves Lomadee configuradas, usa a API oficial de afiliados Lomadee.
 * - Sem chaves privadas, consulta o Catalog System publico VTEX da Americanas e distingue vendedor oficial vs marketplace.
 */
public class AmericanasHybridConnector extends LomadeeRetailerConnector {

    private static final String DEFAULT_PUBLIC_BASE_URL = "https://www.americanas.com.br";
    private static final BigDecimal MIN_REAL_PRICE = new BigDecimal("20.00");

    private final VtexPublicRetailerConnector vtexDelegate;

    public AmericanasHybridConnector(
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
                clock, restClient, objectMapper, DEFAULT_PUBLIC_BASE_URL);
    }

    public AmericanasHybridConnector(
            IntegrationProperties.LomadeeStore storeConfig,
            IntegrationProperties properties,
            ConnectorResilienceExecutor resilienceExecutor,
            PriceAndCurrencyNormalizer normalizer,
            OfferDeduplicator deduplicator,
            Clock clock,
            RestClient restClient,
            ObjectMapper objectMapper,
            String publicBaseUrl
    ) {
        super(RetailerId.AMERICANAS, storeConfig, properties, resilienceExecutor, normalizer, deduplicator, clock, restClient, objectMapper);
        IntegrationProperties.VtexStore vtexCfg = new IntegrationProperties.VtexStore();
        vtexCfg.setEnabled(storeConfig.isEnabled());
        vtexCfg.setSandboxMode(storeConfig.isSandboxMode());
        vtexCfg.setBaseUrl(publicBaseUrl);
        vtexCfg.setDefaultOrderBy("OrderByTopSaleDESC");
        vtexCfg.setDefaultCategory("OUTROS");
        vtexCfg.setOfficialSellerName(""); // Preserva sellerName real (AMERICANAS SA vs terceiros)
        this.vtexDelegate = new VtexPublicRetailerConnector(
                RetailerId.AMERICANAS, vtexCfg, properties, resilienceExecutor,
                normalizer, deduplicator, clock, restClient, objectMapper);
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
        return vtexDelegate.executeRealSearch(criteria).stream()
                .filter(o -> o.pricing() != null
                        && o.pricing().currentPrice() != null
                        && o.pricing().currentPrice().compareTo(MIN_REAL_PRICE) >= 0)
                .toList();
    }
}
