package com.ecommerce.catalogo.integration;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.ConnectorRegistry;
import com.ecommerce.catalogo.integration.connector.RetailerConnector;
import com.ecommerce.catalogo.integration.connector.impl.AmazonConnector;
import com.ecommerce.catalogo.integration.connector.impl.LomadeeRetailerConnector;
import com.ecommerce.catalogo.integration.connector.impl.ShopeeConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorExecutionException;
import com.ecommerce.catalogo.integration.filter.FilterServiceClient;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.OfferSearchOrchestratorService;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResilienceAndDeduplicationTest {

    private IntegrationProperties properties;
    private Clock fixedClock;
    private List<Long> recordedSleeps;
    private ConnectorResilienceExecutor resilience;
    private PriceAndCurrencyNormalizer normalizer;
    private OfferDeduplicator deduplicator;

    @BeforeEach
    void setUp() {
        properties = new IntegrationProperties();
        properties.getResilience().setRetryMaxAttempts(3);
        properties.getResilience().setRetryInitialDelayMs(100);
        properties.getResilience().setCircuitFailureThreshold(2);
        properties.getResilience().setCircuitOpenDurationSeconds(60);

        fixedClock = Clock.fixed(Instant.parse("2026-10-29T23:30:00Z"), ZoneOffset.UTC);
        recordedSleeps = new ArrayList<>();
        resilience = new ConnectorResilienceExecutor(properties, fixedClock, recordedSleeps::add);
        normalizer = new PriceAndCurrencyNormalizer(properties);
        deduplicator = new OfferDeduplicator(properties, fixedClock);
    }

    @Test
    void deveExecutarRetryComBackoffExponencialEmErro429TooManyRequests() {
        AtomicInteger attempts = new AtomicInteger();
        String result = resilience.execute(RetailerId.SHOPEE, 0.0, () -> {
            int n = attempts.incrementAndGet();
            if (n < 3) {
                throw HttpClientErrorException.create(
                        HttpStatus.TOO_MANY_REQUESTS, "Rate limit", org.springframework.http.HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
            }
            return "OK_APOS_RETRY";
        });

        assertThat(result).isEqualTo("OK_APOS_RETRY");
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(recordedSleeps).hasSize(2);
        assertThat(recordedSleeps.get(1)).isGreaterThan(recordedSleeps.get(0));
    }

    @Test
    void deveAbrirCircuitBreakerAposFalhasConsecutivasEBloquearChamadasImediatamente() {
        properties.getResilience().setRetryMaxAttempts(1);

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> resilience.execute(RetailerId.AMAZON, 0.0, () -> {
                throw HttpServerErrorException.create(
                        HttpStatus.SERVICE_UNAVAILABLE, "Down", org.springframework.http.HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
            })).isInstanceOf(ConnectorExecutionException.class);
        }

        assertThat(resilience.snapshot(RetailerId.AMAZON).circuitState()).isEqualTo("OPEN");

        assertThatThrownBy(() -> resilience.execute(RetailerId.AMAZON, 0.0, () -> "NUNCA_CHAMADO"))
                .isInstanceOf(ConnectorExecutionException.class)
                .hasMessageContaining("Circuit Breaker ABERTO");
    }

    @Test
    void deveNormalizarUsdParaBrlEDeduplicarMesmoEanEntreLojasPreservandoMenorCustoEfetivo() {
        UnifiedOffer.Pricing usdPricing = normalizer.buildPricing(
                new BigDecimal("100.00"), new BigDecimal("150.00"), "USD", null, null, false);
        assertThat(usdPricing.currency()).isEqualTo("BRL");
        assertThat(usdPricing.currentPrice()).isEqualByComparingTo("575.00");
        assertThat(usdPricing.originalPrice()).isEqualByComparingTo("862.50");
        assertThat(usdPricing.discountPercentage()).isEqualByComparingTo("33.33");

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        properties.getRetailers().getShopee().setSandboxMode(true);
        properties.getRetailers().getAmazon().setEnabled(true);
        properties.getRetailers().getAmazon().setSandboxMode(true);
        properties.getRetailers().getMagalu().setEnabled(true);
        properties.getRetailers().getMagalu().setSandboxMode(true);
        // Mercado Livre habilitado SEM credenciais e SEM sandbox para provar falha parcial isolada
        properties.getRetailers().getMercadolivre().setEnabled(true);
        properties.getRetailers().getMercadolivre().setSandboxMode(false);

        ShopeeConnector shopee = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), mapper);
        AmazonConnector amazon = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), mapper);
        RetailerConnector magalu = new LomadeeRetailerConnector(
                RetailerId.MAGALU, properties.getRetailers().getMagalu(),
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder().build(), mapper);
        var ml = new com.ecommerce.catalogo.integration.connector.impl.MercadoLivreConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), mapper);

        ConnectorRegistry registry = new ConnectorRegistry(List.of(shopee, amazon, magalu, ml));
        FilterServiceClient filterClient = new FilterServiceClient(properties, RestClient.builder(), fixedClock, "test-app");
        var executor = Executors.newFixedThreadPool(4);
        try {
            OfferSearchOrchestratorService orchestrator = new OfferSearchOrchestratorService(
                    registry, deduplicator, filterClient, executor, fixedClock);

            AggregatedSearchResponse resp = orchestrator.searchAcrossRetailers(
                    new SearchCriteria("Galaxy S24", null, null, null, Set.of(), true, 1, 20), false);

            // Shopee (R$ 3499), Magalu (R$ 3349) e Amazon (R$ 3299) possuem o mesmo EAN 7891234567890:
            // Deduplicação cross-store deve colapsar os 3 em 1 única oferta vencedora (Amazon R$ 3299.00)
            // E o Mercado Livre sem credenciais não deve derrubar a busca!
            assertThat(resp.sandboxDataIncluded()).isTrue();
            assertThat(resp.deduplication().totalRawOffers()).isEqualTo(3);
            assertThat(resp.deduplication().crossStoreGroupsMatched()).isEqualTo(1);
            assertThat(resp.deduplication().crossStoreDuplicatesCollapsed()).isEqualTo(2);
            assertThat(resp.offers()).hasSize(1);
            assertThat(resp.offers().get(0).retailer()).isEqualTo(RetailerId.AMAZON);
            assertThat(resp.offers().get(0).pricing().currentPrice()).isEqualByComparingTo("3299.00");
            assertThat(resp.storeStatuses())
                    .anyMatch(s -> s.retailer() == RetailerId.MERCADO_LIVRE && "SKIPPED_MISSING_CREDENTIALS".equals(s.status()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void deveReverterDeduplicacaoDeDespachoQuandoApiDeFiltrosFalharParaPermitirReenvio() {
        properties.getFilterApi().setEnabled(true);
        properties.getFilterApi().setBaseUrl("http://localhost:8081");
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(true);

        RestClient.Builder failingBuilder = RestClient.builder();
        org.springframework.test.web.client.MockRestServiceServer server =
                org.springframework.test.web.client.MockRestServiceServer.bindTo(failingBuilder).build();
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(
                        HttpStatus.SERVICE_UNAVAILABLE));

        ShopeeConnector shopee = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), new ObjectMapper().findAndRegisterModules());
        ConnectorRegistry registry = new ConnectorRegistry(List.of(shopee));
        FilterServiceClient filterClient = new FilterServiceClient(properties, failingBuilder, fixedClock, "test-app");
        var executor = Executors.newFixedThreadPool(2);
        try {
            OfferSearchOrchestratorService orchestrator = new OfferSearchOrchestratorService(
                    registry, deduplicator, filterClient, executor, fixedClock);

            AggregatedSearchResponse first = orchestrator.searchAcrossRetailers(
                    new SearchCriteria("Galaxy S24", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 20), true);
            assertThat(first.filterDispatch().status()).isEqualTo("FAILED_DEGRADED");

            // Como o envio falhou, na segunda tentativa as ofertas NAO devem ter sido marcadas como ja vistas
            List<UnifiedOffer> unseenAgain = deduplicator.filterUnseenForDispatch(first.offers());
            assertThat(unseenAgain).hasSize(first.offers().size());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void deduplicatorDevePreservarOfertasComMesmoTituloEExternalIdDiferenteSemEan() {
        Instant now = fixedClock.instant();
        UnifiedOffer a = new UnifiedOffer(
                "id-1", RetailerId.KABUM, "KABUM_PUBLIC_CATALOG", DataSourceMode.REAL,
                "KBM-1001", null, null, "Monitor Gamer 24 Full HD",
                "https://www.kabum.com.br/produto/1001", "https://www.kabum.com.br/produto/1001?utm_source=acho",
                null, normalizer.buildPricing(new BigDecimal("699.00"), new BigDecimal("999.00"), "BRL", null, null, false),
                null, new UnifiedOffer.Category(null, "informatica"), null, null, null,
                new UnifiedOffer.Stock(true, 10), new UnifiedOffer.Timestamps(now, now.plusSeconds(3600)), "h1"
        );
        UnifiedOffer b = new UnifiedOffer(
                "id-2", RetailerId.MERCADO_LIVRE, "MERCADO_LIVRE_API", DataSourceMode.REAL,
                "MLB-2002", null, null, "Monitor Gamer 24 Full HD",
                "https://produto.mercadolivre.com.br/MLB-2002", "https://produto.mercadolivre.com.br/MLB-2002?matt_tool=1",
                null, normalizer.buildPricing(new BigDecimal("749.00"), new BigDecimal("999.00"), "BRL", null, null, false),
                null, new UnifiedOffer.Category(null, "informatica"), null, null, null,
                new UnifiedOffer.Stock(true, 10), new UnifiedOffer.Timestamps(now, now.plusSeconds(3600)), "h2"
        );
        UnifiedOffer duplicateExact = new UnifiedOffer(
                "id-3", RetailerId.KABUM, "KABUM_PUBLIC_CATALOG", DataSourceMode.REAL,
                "KBM-1001", null, null, "Monitor Gamer 24 Full HD",
                "https://www.kabum.com.br/produto/1001", "https://www.kabum.com.br/produto/1001?utm_source=acho",
                null, normalizer.buildPricing(new BigDecimal("649.00"), new BigDecimal("999.00"), "BRL", null, null, false),
                null, new UnifiedOffer.Category(null, "informatica"), null, null, null,
                new UnifiedOffer.Stock(true, 10), new UnifiedOffer.Timestamps(now, now.plusSeconds(3600)), "h3"
        );

        OfferDeduplicator.DeduplicationResult res = deduplicator.deduplicate(List.of(a, b, duplicateExact), true);
        assertThat(res.offers()).hasSize(2);
        assertThat(res.intraStoreDuplicatesRemoved()).isEqualTo(1);
        assertThat(res.crossStoreDuplicatesCollapsed()).isZero();
        assertThat(res.offers()).extracting(UnifiedOffer::externalId).containsExactlyInAnyOrder("KBM-1001", "MLB-2002");
        assertThat(res.offers().stream().filter(o -> "KBM-1001".equals(o.externalId())).findFirst().orElseThrow()
                .pricing().currentPrice()).isEqualByComparingTo("649.00");
    }

    @Test
    void deduplicatorDeveDeduplicarShopeeComLinkEstavelEContinuarOperandoSeShopeeFalhar() {
        Instant now = fixedClock.instant();
        UnifiedOffer shp1 = new UnifiedOffer(
                "shp-1", RetailerId.SHOPEE, "SHOPEE_CURATED", DataSourceMode.REAL,
                "18699254225", null, null, "Creatina Monohidratada Pura 300g Dark Lab",
                "https://shopee.com.br/product/1242044379/18699254225", "https://s.shopee.com.br/3VmSFnOUcg",
                null, normalizer.buildPricing(new BigDecimal("39.90"), new BigDecimal("74.90"), "BRL", null, null, false),
                null, new UnifiedOffer.Category(null, "esporte-e-lazer"), null, null, null,
                new UnifiedOffer.Stock(true, null), new UnifiedOffer.Timestamps(now, now.plusSeconds(86400)), "h-shp1"
        );
        UnifiedOffer shpDup = new UnifiedOffer(
                "shp-2", RetailerId.SHOPEE, "SHOPEE_CURATED", DataSourceMode.REAL,
                "18699254225", null, null, "Creatina Monohidratada Pura 300g Dark Lab",
                "https://shopee.com.br/product/1242044379/18699254225", "https://s.shopee.com.br/3VmSFnOUcg",
                null, normalizer.buildPricing(new BigDecimal("39.90"), new BigDecimal("74.90"), "BRL", null, null, false),
                null, new UnifiedOffer.Category(null, "esporte-e-lazer"), null, null, null,
                new UnifiedOffer.Stock(true, null), new UnifiedOffer.Timestamps(now, now.plusSeconds(86400)), "h-shp1"
        );

        OfferDeduplicator.DeduplicationResult dedup = deduplicator.deduplicate(List.of(shp1, shpDup), true);
        assertThat(dedup.offers()).hasSize(1);
        assertThat(dedup.intraStoreDuplicatesRemoved()).isEqualTo(1);

        // Se Shopee estiver sem Open API e sem catálogo curado, Amazon em sandbox continua funcionando normalmente
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setCuratedCatalogEnabled(false);
        properties.getRetailers().getShopee().setAppId("");
        properties.getRetailers().getShopee().setAppSecret("");
        properties.getRetailers().getAmazon().setEnabled(true);
        properties.getRetailers().getAmazon().setSandboxMode(true);

        ShopeeConnector shopee = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), new ObjectMapper().findAndRegisterModules());
        AmazonConnector amazon = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), new ObjectMapper().findAndRegisterModules());
        ConnectorRegistry registry = new ConnectorRegistry(List.of(shopee, amazon));
        FilterServiceClient filterClient = new FilterServiceClient(properties, RestClient.builder(), fixedClock, "test-app");
        var executor = Executors.newFixedThreadPool(2);
        try {
            OfferSearchOrchestratorService orchestrator = new OfferSearchOrchestratorService(
                    registry, deduplicator, filterClient, executor, fixedClock);
            AggregatedSearchResponse resp = orchestrator.searchAcrossRetailers(
                    new SearchCriteria("Galaxy S24", null, null, null, Set.of(RetailerId.SHOPEE, RetailerId.AMAZON), true, 1, 10), false);
            assertThat(resp.offers()).hasSize(1);
            assertThat(resp.offers().get(0).retailer()).isEqualTo(RetailerId.AMAZON);
            assertThat(resp.storeStatuses())
                    .anyMatch(s -> s.retailer() == RetailerId.SHOPEE && "SKIPPED_MISSING_CREDENTIALS".equals(s.status()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void interleaveByRetailerDevePriorizarPesoDaShopeeELojaOficialNoRoundRobin() {
        Instant now = fixedClock.instant();
        var pricing = normalizer.buildPricing(new BigDecimal("49.90"), new BigDecimal("99.90"), "BRL", null, null, false);
        var stock = new UnifiedOffer.Stock(true, 10);
        var ts = new UnifiedOffer.Timestamps(now, now.plusSeconds(3600));
        var cat = new UnifiedOffer.Category(null, "tecnologia");

        UnifiedOffer shpRegular = new UnifiedOffer(
                "s1", RetailerId.SHOPEE, "SHOPEE_CURATED", DataSourceMode.REAL, "s1", null, null, "Shopee Comum",
                "https://shopee.com.br/product/1/1", "https://s.shopee.com.br/s1",
                "https://down-br.img.susercontent.com/file/a", pricing, null, cat, null, null, null, stock, ts, "h1");
        UnifiedOffer shpLegacyTag = new UnifiedOffer(
                "s2", RetailerId.SHOPEE, "SHOPEE_CURATED", DataSourceMode.REAL, "s2", null, null, "Shopee Curada",
                "https://shopee.com.br/product/1/2", "https://s.shopee.com.br/s2",
                "https://down-br.img.susercontent.com/file/b", pricing, null, cat, null, null, null, stock, ts, "h2");
        UnifiedOffer shpOfficial = new UnifiedOffer(
                "s3", RetailerId.SHOPEE, "SHOPEE_CURATED", DataSourceMode.REAL, "s3", null, null, "Shopee Oficial",
                "https://shopee.com.br/product/1/3", "https://s.shopee.com.br/s3",
                "https://down-br.img.susercontent.com/file/c", pricing, null, cat, null,
                new UnifiedOffer.Seller("1", "Oficial", true, "OFFICIAL_MALL"), null, stock, ts, "h3");
        UnifiedOffer shpExtra = new UnifiedOffer(
                "s4", RetailerId.SHOPEE, "SHOPEE_CURATED", DataSourceMode.REAL, "s4", null, null, "Shopee Extra",
                "https://shopee.com.br/product/1/4", "https://s.shopee.com.br/s4",
                "https://down-br.img.susercontent.com/file/d", pricing, null, cat, null, null, null, stock, ts, "h4");

        UnifiedOffer amz1 = new UnifiedOffer(
                "a1", RetailerId.AMAZON, "AMAZON_SITESTRIPE", DataSourceMode.REAL, "a1", null, null, "Amazon 1",
                "https://www.amazon.com.br/dp/B001", "https://www.amazon.com.br/dp/B001?tag=achou",
                "https://m.media-amazon.com/images/a.jpg", pricing, null, cat, null, null, null, stock, ts, "ha1");
        UnifiedOffer amz2 = new UnifiedOffer(
                "a2", RetailerId.AMAZON, "AMAZON_SITESTRIPE", DataSourceMode.REAL, "a2", null, null, "Amazon 2",
                "https://www.amazon.com.br/dp/B002", "https://www.amazon.com.br/dp/B002?tag=achou",
                "https://m.media-amazon.com/images/b.jpg", pricing, null, cat, null, null, null, stock, ts, "ha2");

        List<UnifiedOffer> mixed = com.ecommerce.catalogo.integration.service.OfferSearchOrchestratorService
                .interleaveByRetailer(List.of(shpRegular, shpLegacyTag, shpOfficial, shpExtra, amz1, amz2), 4, 3);

        assertThat(mixed).hasSize(4);
        assertThat(mixed).extracting(UnifiedOffer::externalId).containsExactly("s3", "s1", "s2", "a1");
    }
}

