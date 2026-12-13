package com.ecommerce.catalogo.integration;

import com.ecommerce.catalogo.controller.dto.MercadoLivreAffiliateOfferRequest;
import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.impl.MercadoLivreConnector;
import com.ecommerce.catalogo.integration.connector.impl.lomadee.LomadeeApiClient;
import com.ecommerce.catalogo.integration.connector.impl.lomadee.LomadeeCatalogConnector;
import com.ecommerce.catalogo.integration.connector.impl.lomadee.LomadeeRateLimiter;
import com.ecommerce.catalogo.integration.connector.impl.lomadee.LomadeeStoreWhitelistLoader;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.exception.ConnectorExecutionException;
import com.ecommerce.catalogo.integration.filter.FilterDispatchOutcome;
import com.ecommerce.catalogo.integration.filter.FilterServiceClient;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.ecommerce.catalogo.integration.sync.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class LomadeeAndMercadoLivreIntegrationTest {

    private IntegrationProperties properties;
    private Clock fixedClock;
    private ObjectMapper objectMapper;
    private ConnectorResilienceExecutor resilience;
    private PriceAndCurrencyNormalizer normalizer;
    private OfferDeduplicator deduplicator;

    @BeforeEach
    void setUp() {
        properties = new IntegrationProperties();
        fixedClock = Clock.fixed(Instant.parse("2026-12-13T22:00:00Z"), ZoneOffset.UTC);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        resilience = new ConnectorResilienceExecutor(properties, fixedClock, ms -> {});
        normalizer = new PriceAndCurrencyNormalizer(properties);
        deduplicator = new OfferDeduplicator(properties, fixedClock);
    }

    @Test
    void lomadeeRateLimiterDeveAplicarLimiteDedicadoDe10ReqPorMinutoEmProducts() {
        properties.getLomadee().setMaxGlobalRequestsPerMinute(60);
        properties.getLomadee().setMaxProductRequestsPerMinute(10);

        AtomicLong nowMs = new AtomicLong(1_700_000_000_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };
        List<Long> sleeps = new ArrayList<>();
        LomadeeRateLimiter limiter = new LomadeeRateLimiter(properties, mutableClock, ms -> {
            sleeps.add(ms);
            nowMs.addAndGet(ms);
        });

        for (int i = 0; i < 11; i++) {
            limiter.acquire(true);
        }

        assertThat(sleeps).hasSize(1);
        assertThat(sleeps.get(0)).isGreaterThanOrEqualTo(60_000L);
    }

    @Test
    void resilienceExecutorDeveRespeitarRetryAfterEmHttp429() {
        properties.getResilience().setRetryMaxAttempts(2);
        List<Long> sleeps = new ArrayList<>();
        ConnectorResilienceExecutor exec = new ConnectorResilienceExecutor(properties, fixedClock, sleeps::add);

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient client = builder.build();

        HttpHeaders headers429 = new HttpHeaders();
        headers429.add(HttpHeaders.RETRY_AFTER, "7");
        server.expect(requestTo("https://api.lomadee.com.br/affiliate/channels"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(headers429));
        server.expect(requestTo("https://api.lomadee.com.br/affiliate/channels"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        String result = exec.execute(RetailerId.LOMADEE, 10.0, () ->
                client.get().uri("https://api.lomadee.com.br/affiliate/channels").retrieve().body(String.class));

        server.verify();
        assertThat(result).contains("data");
        assertThat(sleeps).containsExactly(7000L);
    }

    @Test
    void lomadeeApiClientDeveReportarErroDeRotaEEscopoEm401E403() {
        properties.getLomadee().setApiKey("lmd_production_teste");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        LomadeeRateLimiter limiter = new LomadeeRateLimiter(properties, fixedClock, ms -> {});
        LomadeeApiClient client = new LomadeeApiClient(properties, builder.build(), objectMapper, limiter);

        server.expect(requestTo("https://api.lomadee.com.br/affiliate/channels"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(startsWith("https://api.lomadee.com.br/affiliate/products")))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        assertThatThrownBy(client::listChannels)
                .isInstanceOf(ConnectorExecutionException.class)
                .hasMessageContaining("/affiliate/channels")
                .hasMessageContaining("channels:read");

        assertThatThrownBy(() -> client.fetchProducts(List.of("6d69265c-6b83-4ff4-916f-95a75057947d"), "", 1, 10))
                .isInstanceOf(ConnectorExecutionException.class)
                .hasMessageContaining("/affiliate/products")
                .hasMessageContaining("products:read");
        server.verify();
    }

    @Test
    void lomadeeCatalogConnectorDeveConsultarPayloadRealENormalizarComDeepLinkOficial() {
        properties.getLomadee().setEnabled(true);
        properties.getLomadee().setSandboxMode(false);
        properties.getLomadee().setApiKey("lmd_production_teste");
        properties.getLomadee().setSourceId("f3c4d81f-1d48-43e1-9c44-2ea616b60ac6");
        properties.getLomadee().setChannelSlug("acho-ofertas");
        properties.getLomadee().setMinDiscountPercentage(new BigDecimal("10.0"));

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        LomadeeRateLimiter limiter = new LomadeeRateLimiter(properties, fixedClock, ms -> {});
        LomadeeApiClient apiClient = new LomadeeApiClient(properties, builder.build(), objectMapper, limiter);
        LomadeeStoreWhitelistLoader whitelistLoader = new LomadeeStoreWhitelistLoader(properties, objectMapper) {
            @Override
            public List<LomadeeStoreEntry> loadEnabledProductStores() {
                return List.of(new LomadeeStoreEntry(
                        "friopecas", "Friopeças", "e36f5bbb-3e5f-42e2-be4c-6c32dac101c2",
                        "eletrodomesticos", true, true, "ATIVA_COM_CATALOGO_E_DESCONTOS"));
            }
        };

        String realProductsJson = """
                {
                  "data": [
                    {
                      "_id": "6851c116cd2fe4fb974f9354",
                      "id": "1034307",
                      "organizationId": "e36f5bbb-3e5f-42e2-be4c-6c32dac101c2",
                      "available": true,
                      "name": "Ar Condicionado Split Hi Wall Inverter Philco 12000 BTU/h",
                      "url": "https://www.friopecas.com.br/split-philco-hw-12k-220-f-in-1034307/p",
                      "images": [{ "url": "https://friopecas.vteximg.com.br/arquivos/ids/246155/foto.jpg" }],
                      "categories": [{ "id": 270, "name": "home_utilities" }],
                      "options": [
                        {
                          "id": "1034307",
                          "ean": "7891356120084",
                          "name": "Ar Condicionado Split Hi Wall Inverter Philco 12000 BTU/h",
                          "available": true,
                          "pricing": [{ "listPrice": 3132.80, "price": 2448.00 }],
                          "stocks": [{ "value": 15 }],
                          "seller": "Friopeças Paraíba"
                        }
                      ]
                    },
                    {
                      "id": "1032942",
                      "organizationId": "e36f5bbb-3e5f-42e2-be4c-6c32dac101c2",
                      "available": true,
                      "name": "Sem Desconto Real",
                      "url": "https://www.friopecas.com.br/sem-desconto/p",
                      "images": [{ "url": "https://friopecas.vteximg.com.br/arquivos/ids/2/foto.jpg" }],
                      "options": [
                        {
                          "id": "1032942",
                          "available": true,
                          "pricing": [{ "listPrice": 1000.00, "price": 1000.00 }],
                          "stocks": [{ "value": 5 }]
                        }
                      ]
                    }
                  ]
                }
                """;

        server.expect(requestTo("https://api.lomadee.com.br/affiliate/products?isAvailable=true&page=1&limit=25&organizationIds=e36f5bbb-3e5f-42e2-be4c-6c32dac101c2"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("x-api-key", "lmd_production_teste"))
                .andRespond(withSuccess(realProductsJson, MediaType.APPLICATION_JSON));

        LomadeeCatalogConnector connector = new LomadeeCatalogConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, apiClient, whitelistLoader, objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.LOMADEE), true, 1, 50));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.retailer()).isEqualTo(RetailerId.LOMADEE);
        assertThat(offer.externalId()).isEqualTo("friopecas:1034307");
        assertThat(offer.seller().name()).isEqualTo("Friopeças");
        assertThat(offer.seller().isOfficialStore()).isTrue();
        assertThat(offer.pricing().currentPrice()).isEqualByComparingTo("2448.00");
        assertThat(offer.pricing().originalPrice()).isEqualByComparingTo("3132.80");
        assertThat(offer.urlAffiliate()).startsWith("https://lmdee.link/deep/acho-ofertas?url=");
        assertThat(offer.urlAffiliate()).contains("mdasc=acho_friopecas");
    }

    @Test
    void mercadoLivreConnectorDeveFiltrarDescontoEstoqueReputacaoERotarRefreshToken() {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setAccessToken("expired-token");
        cfg.setClientId("ml-id");
        cfg.setClientSecret("ml-secret");
        cfg.setRefreshToken("refresh-1");
        cfg.setAffiliateTool("82075294");
        cfg.setAffiliateWord("alveseduardo20221020214029");
        cfg.setSearchTerms("iphone");
        cfg.setMinDiscountPercentage(new BigDecimal("10.0"));

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo(startsWith("https://api.mercadolibre.com/sites/MLB/search")))
                .andExpect(header("Authorization", "Bearer expired-token"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        server.expect(requestTo("https://api.mercadolibre.com/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("refresh_token=refresh-1")))
                .andRespond(withSuccess("{\"access_token\":\"fresh-token\",\"refresh_token\":\"refresh-2\"}", MediaType.APPLICATION_JSON));

        String mlSearchJson = """
                {
                  "results": [
                    {
                      "id": "MLB1027172667",
                      "title": "Apple iPhone 15 128 GB Azul",
                      "price": 4299.00,
                      "original_price": 5499.00,
                      "currency_id": "BRL",
                      "available_quantity": 10,
                      "status": "active",
                      "permalink": "https://www.mercadolivre.com.br/apple-iphone-15/p/MLB1027172667",
                      "thumbnail": "http://http2.mlstatic.com/D_111-I.jpg",
                      "official_store_id": 10,
                      "shipping": { "free_shipping": true, "logistic_type": "fulfillment" },
                      "seller": { "id": 1, "nickname": "APPLE_OFICIAL", "seller_reputation": { "level_id": "5_green" } }
                    },
                    {
                      "id": "MLB222",
                      "title": "Item Sem Desconto",
                      "price": 100.00,
                      "original_price": 100.00,
                      "available_quantity": 5,
                      "permalink": "https://produto.mercadolivre.com.br/MLB-222",
                      "seller": { "id": 2, "nickname": "LOJA2", "seller_reputation": { "level_id": "5_green" } }
                    },
                    {
                      "id": "MLB333",
                      "title": "Vendedor Reputacao Vermelha",
                      "price": 100.00,
                      "original_price": 200.00,
                      "available_quantity": 5,
                      "permalink": "https://produto.mercadolivre.com.br/MLB-333",
                      "seller": { "id": 3, "nickname": "LOJA3", "seller_reputation": { "level_id": "1_red" } }
                    }
                  ]
                }
                """;

        server.expect(requestTo(startsWith("https://api.mercadolibre.com/sites/MLB/search")))
                .andExpect(header("Authorization", "Bearer fresh-token"))
                .andRespond(withSuccess(mlSearchJson, MediaType.APPLICATION_JSON));

        MercadoLivreConnector connector = new MercadoLivreConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("iphone", null, null, null, Set.of(RetailerId.MERCADO_LIVRE), true, 1, 20));

        server.verify();
        assertThat(offers).hasSize(1);
        assertThat(offers.get(0).externalId()).isEqualTo("MLB1027172667");
        assertThat(offers.get(0).urlAffiliate())
                .contains("matt_tool=82075294")
                .contains("matt_word=alveseduardo20221020214029");
    }

    @Test
    void filterServiceClientDeveBloquearUrlCruaDoMercadoLivreEAceitarMeliLaOuParametrosValidos() {
        properties.getFilterApi().setEnabled(true);
        properties.getFilterApi().setBaseUrl("http://localhost:8081");
        properties.getRetailers().getMercadolivre().setAffiliateTool("82075294");
        properties.getRetailers().getMercadolivre().setAffiliateWord("alveseduardo20221020214029");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        Instant now = fixedClock.instant();
        UnifiedOffer.Pricing pricing = normalizer.buildPricing(new BigDecimal("100"), new BigDecimal("200"), "BRL", null, null, false);

        // Oferta sem rastreamento e com urlOriginal não-ML (não reconstruível) -> deve ser excluída!
        UnifiedOffer rawUnsafe = new UnifiedOffer(
                "1", RetailerId.MERCADO_LIVRE, "MERCADO_LIVRE_API", DataSourceMode.REAL,
                "MLB-RAW", null, "SKU-1", "Produto Sem Tag",
                "https://externo.exemplo.com/produto", "https://www.mercadolivre.com.br/p/MLB123",
                "https://http2.mlstatic.com/a.jpg", pricing, null,
                new UnifiedOffer.Category(null, "outros"), null, null, null,
                new UnifiedOffer.Stock(true, 5), new UnifiedOffer.Timestamps(now, now.plusSeconds(3600)), "h1");

        // Oferta com link curto oficial meli.la -> deve passar!
        UnifiedOffer officialMeliLa = new UnifiedOffer(
                "2", RetailerId.MERCADO_LIVRE, "MERCADO_LIVRE_AFFILIATE", DataSourceMode.REAL,
                "MLB1027172667", null, "SKU-2", "Apple iPhone 15 128 GB",
                "https://www.mercadolivre.com.br/apple-iphone-15/p/MLB1027172667", "https://meli.la/23RXCoa",
                "https://http2.mlstatic.com/b.jpg", pricing, null,
                new UnifiedOffer.Category(null, "celulares-e-smartphones"), null, null, null,
                new UnifiedOffer.Stock(true, 5), new UnifiedOffer.Timestamps(now, now.plusSeconds(3600)), "h2");

        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("https://meli.la/23RXCoa")))
                .andRespond(withSuccess("{\"batchId\":\"b1\",\"summary\":{\"totalReceived\":1,\"approved\":1,\"rejected\":0},\"results\":[]}",
                        MediaType.APPLICATION_JSON));

        FilterDispatchOutcome outcome = client.dispatchBatch(List.of(rawUnsafe, officialMeliLa), "corr-ml");
        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.sentOffersCount()).isEqualTo(1);
    }

    @Test
    void mercadoLivreConnectorDeveExigirMattToolEMattWordEManualAceitarMeliLa() {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        cfg.setAffiliateTool("");
        cfg.setAffiliateWord("");

        MercadoLivreConnector semConfig = new MercadoLivreConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper);
        assertThatThrownBy(() -> semConfig.buildAffiliateUrl("https://www.mercadolivre.com.br/p/MLB1", null))
                .isInstanceOf(ConnectorConfigurationException.class);

        cfg.setAffiliateTool("82075294");
        cfg.setAffiliateWord("alveseduardo20221020214029");
        MercadoLivreAffiliateOfferRequest req = new MercadoLivreAffiliateOfferRequest(
                "MLB1027172667", "Apple iPhone 15 128 GB Azul",
                new BigDecimal("4299.00"), new BigDecimal("5499.00"),
                "https://meli.la/23RXCoa",
                "https://www.mercadolivre.com.br/apple-iphone-15-128-gb-azul-distribuidor-autorizado/p/MLB1027172667",
                "https://http2.mlstatic.com/D_NQ_NP_123-O.jpg",
                "celulares-e-smartphones", "Apple Oficial", true, true, true, 10, true,
                new BigDecimal("4.9"), 120, 500, true);
        UnifiedOffer built = semConfig.buildCuratedOffer(req);
        assertThat(built.urlAffiliate()).isEqualTo("https://meli.la/23RXCoa");
    }

    @Test
    void affiliateSyncServiceDeveIsolarFalhaDoMercadoLivreSemInterromperLomadee() {
        AffiliateSyncProvider failingMl = new AffiliateSyncProvider() {
            @Override public String providerCode() { return "MERCADO_LIVRE"; }
            @Override public RetailerId retailerId() { return RetailerId.MERCADO_LIVRE; }
            @Override public ProviderSyncReport sync(int maxItems) { throw new RuntimeException("Falha simulada ML"); }
        };
        AffiliateSyncProvider okLomadee = new AffiliateSyncProvider() {
            @Override public String providerCode() { return "LOMADEE"; }
            @Override public RetailerId retailerId() { return RetailerId.LOMADEE; }
            @Override public ProviderSyncReport sync(int maxItems) {
                return new ProviderSyncReport("LOMADEE", "SUCCESS", 5, 5, 5, 0, 120L, "OK", fixedClock.instant());
            }
        };

        AffiliateProviderSyncService service = new AffiliateProviderSyncService(
                List.of(failingMl, okLomadee), properties, fixedClock);
        List<ProviderSyncReport> reports = service.syncAll("ALL", 50);

        assertThat(reports).hasSize(2);
        assertThat(reports.get(0).provider()).isEqualTo("MERCADO_LIVRE");
        assertThat(reports.get(0).status()).isEqualTo("FAILED");
        assertThat(reports.get(1).provider()).isEqualTo("LOMADEE");
        assertThat(reports.get(1).status()).isEqualTo("SUCCESS");
        assertThat(reports.get(1).approved()).isEqualTo(5);
    }
}
