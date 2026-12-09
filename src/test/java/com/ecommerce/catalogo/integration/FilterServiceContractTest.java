package com.ecommerce.catalogo.integration;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.filter.FilterDispatchOutcome;
import com.ecommerce.catalogo.integration.filter.FilterServiceClient;
import com.ecommerce.catalogo.integration.model.DataSourceMode;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.ecommerce.catalogo.integration.model.UnifiedOffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Teste de contrato HTTP entre a API de Busca (Serviço 1) e a API de Filtros (Serviço 2).
 */
class FilterServiceContractTest {

    private IntegrationProperties properties;
    private Clock fixedClock;

    @BeforeEach
    void setUp() {
        properties = new IntegrationProperties();
        properties.getFilterApi().setEnabled(true);
        properties.getFilterApi().setBaseUrl("http://localhost:8081");
        properties.getFilterApi().setApiKey("internal-shared-secret-test");
        fixedClock = Clock.fixed(Instant.parse("2026-10-29T23:50:00Z"), ZoneOffset.UTC);
    }

    @Test
    void deveCumprirContratoDeEnvioEmLoteEReceberAvaliacaoDaApiDeFiltros() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String filterApiContractResponse = """
                {
                  "batchId": "b8c4e1a0-92f1-4c11-8d2e-112233445566",
                  "processedAt": "2026-10-29T23:50:02Z",
                  "summary": {
                    "received": 1,
                    "approved": 1,
                    "rejected": 0
                  },
                  "results": [
                    {
                      "internalId": "0192d8f4-7a10-7b2c-9d3e-4f5a6b7c8d9e",
                      "externalId": "2481920391",
                      "retailer": "SHOPEE",
                      "status": "APPROVED",
                      "qualityScore": 92.5,
                      "realDiscountVerified": true,
                      "historicalAvgPrice30d": 5120.00,
                      "historicalLowestPrice90d": 4199.00,
                      "rejectionReasons": []
                    }
                  ]
                }
                """;

        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(header("X-Internal-Api-Key", "internal-shared-secret-test"))
                .andExpect(header("X-Idempotency-Key", notNullValue()))
                .andExpect(header("X-Correlation-Id", "corr-12345"))
                .andExpect(jsonPath("$.batchId").isNotEmpty())
                .andExpect(jsonPath("$.sourceInstance").value("catalogo-promocoes"))
                .andExpect(jsonPath("$.offers[0].internalId").value("0192d8f4-7a10-7b2c-9d3e-4f5a6b7c8d9e"))
                .andExpect(jsonPath("$.offers[0].retailer").value("SHOPEE"))
                .andExpect(jsonPath("$.offers[0].dataSourceMode").value("REAL"))
                .andExpect(jsonPath("$.offers[0].externalId").value("2481920391"))
                .andExpect(jsonPath("$.offers[0].urlAffiliate").value("https://s.shopee.com.br/4f9aBcDeFg"))
                .andExpect(jsonPath("$.offers[0].pricing.currency").value("BRL"))
                .andExpect(jsonPath("$.offers[0].pricing.currentPrice").value(4299.00))
                .andExpect(jsonPath("$.offers[0].pricing.originalPrice").value(5499.00))
                .andRespond(withSuccess(filterApiContractResponse, MediaType.APPLICATION_JSON));

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");

        FilterDispatchOutcome outcome = client.dispatchBatch(List.of(sampleOffer()), "corr-12345");

        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.sentOffersCount()).isEqualTo(1);
        assertThat(outcome.approvedCount()).isEqualTo(1);
        assertThat(outcome.rejectedCount()).isEqualTo(0);
        assertThat(outcome.filterResponse().results()).hasSize(1);
        assertThat(outcome.filterResponse().results().get(0).qualityScore()).isEqualByComparingTo("92.5");
    }

    @Test
    void deveDegradarGraciosamenteQuandoApiDeFiltrosEstiverIndisponivel503() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome outcome = client.dispatchBatch(List.of(sampleOffer()), "corr-falha");

        server.verify();
        assertThat(outcome.status()).isEqualTo("FAILED_DEGRADED");
        assertThat(outcome.errorMessage()).isNotBlank();
    }

    @Test
    void deveExecutarRetryCurtoEm503QuandoRetryMaxAttemptsForMaiorQueUm() {
        properties.getFilterApi().setRetryMaxAttempts(2);
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        String okResp = """
                {
                  "batchId": "b-retry-ok",
                  "processedAt": "2026-10-29T23:50:05Z",
                  "summary": { "received": 1, "approved": 1, "rejected": 0 },
                  "results": []
                }
                """;
        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andRespond(withSuccess(okResp, MediaType.APPLICATION_JSON));

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome outcome = client.dispatchBatch(List.of(sampleOffer()), "corr-retry");

        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.approvedCount()).isEqualTo(1);
    }

    @Test
    void deveRejeitarOfertaAmazonSemTagSiteStripeValidaEReescreverQuandoPossivel() {
        properties.getRetailers().getAmazon().setPartnerTag("achoupromo0f-20");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String okResp = """
                {
                  "batchId": "b-amz-guard",
                  "processedAt": "2026-10-29T23:50:02Z",
                  "summary": { "received": 2, "approved": 2, "rejected": 0 },
                  "results": []
                }
                """;
        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.offers.length()").value(2))
                .andExpect(jsonPath("$.offers[0].externalId").value("B09V3KXJPB"))
                .andExpect(jsonPath("$.offers[0].urlAffiliate").value("https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR"))
                .andExpect(jsonPath("$.offers[1].externalId").value("B0CS5XYZ99"))
                .andExpect(jsonPath("$.offers[1].urlAffiliate").value("https://www.amazon.com.br/dp/B0CS5XYZ99?tag=achoupromo0f-20"))
                .andRespond(withSuccess(okResp, MediaType.APPLICATION_JSON));

        UnifiedOffer invalidAmazonNoAsin = amazonOffer(
                "SEM-ASIN",
                "https://evil.example.com/item",
                "https://evil.example.com/item"
        );
        UnifiedOffer amazonWithoutTag = amazonOffer(
                "B09V3KXJPB",
                "https://www.amazon.com.br/dp/B09V3KXJPB",
                "https://www.amazon.com.br/dp/B09V3KXJPB?tag=outra-20"
        );
        UnifiedOffer amazonWithValidTag = amazonOffer(
                "B0CS5XYZ99",
                "https://www.amazon.com.br/dp/B0CS5XYZ99",
                "https://www.amazon.com.br/dp/B0CS5XYZ99?tag=achoupromo0f-20"
        );

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome outcome = client.dispatchBatch(
                List.of(invalidAmazonNoAsin, amazonWithoutTag, amazonWithValidTag), "corr-amz-guard");

        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.sentOffersCount()).isEqualTo(2);

        // Quando só há oferta Amazon sem tag e sem forma de gerar SiteStripe, não dispara chamada HTTP
        RestClient.Builder emptyBuilder = RestClient.builder();
        MockRestServiceServer emptyServer = MockRestServiceServer.bindTo(emptyBuilder).build();
        FilterServiceClient emptyClient = new FilterServiceClient(properties, emptyBuilder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome skipped = emptyClient.dispatchBatch(List.of(invalidAmazonNoAsin), "corr-amz-skip");
        emptyServer.verify();
        assertThat(skipped.status()).isEqualTo("SKIPPED_EMPTY_OR_ALREADY_SEEN");
        assertThat(skipped.sentOffersCount()).isZero();
    }

    @Test
    void deveParticionarLoteAcimaDeDuzentasOfertasSemQuebrarLoja() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String chunkResp1 = """
                { "batchId": "c1", "processedAt": "2026-10-29T23:50:02Z", "summary": { "received": 150, "approved": 150, "rejected": 0 }, "results": [] }
                """;
        String chunkResp2 = """
                { "batchId": "c2", "processedAt": "2026-10-29T23:50:03Z", "summary": { "received": 100, "approved": 99, "rejected": 1 }, "results": [] }
                """;
        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(jsonPath("$.offers.length()").value(150))
                .andExpect(jsonPath("$.fullStoreSync").value(true))
                .andRespond(withSuccess(chunkResp1, MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(jsonPath("$.offers.length()").value(100))
                .andExpect(jsonPath("$.fullStoreSync").value(true))
                .andRespond(withSuccess(chunkResp2, MediaType.APPLICATION_JSON));

        List<UnifiedOffer> largeBatch = new java.util.ArrayList<>();
        for (int i = 0; i < 150; i++) {
            largeBatch.add(offerForStore(RetailerId.SHOPEE, "SHP-" + i));
        }
        for (int i = 0; i < 100; i++) {
            largeBatch.add(offerForStore(RetailerId.KABUM, "KBM-" + i));
        }

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome outcome = client.dispatchBatch(largeBatch, "corr-chunk", true);

        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.sentOffersCount()).isEqualTo(250);
        assertThat(outcome.approvedCount()).isEqualTo(249);
        assertThat(outcome.rejectedCount()).isEqualTo(1);
    }

    @Test
    void deveExcluirOfertasShopeeComLinkInvalidoOuForaDeHostPermitidoLogandoCorrelationId() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String okResp = """
                {
                  "batchId": "b-shp-guard",
                  "processedAt": "2026-10-29T23:50:02Z",
                  "summary": { "received": 2, "approved": 2, "rejected": 0 },
                  "results": []
                }
                """;
        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Correlation-Id", "corr-shp-guard"))
                .andExpect(jsonPath("$.offers.length()").value(2))
                .andExpect(jsonPath("$.offers[0].externalId").value("18699254225"))
                .andExpect(jsonPath("$.offers[0].urlAffiliate").value("https://s.shopee.com.br/3VmSFnOUcg"))
                .andExpect(jsonPath("$.offers[1].externalId").value("19899586753"))
                .andExpect(jsonPath("$.offers[1].urlAffiliate").value("https://shope.ee/shortOk1"))
                .andRespond(withSuccess(okResp, MediaType.APPLICATION_JSON));

        UnifiedOffer validShortBr = shopeeOffer("18699254225", "https://s.shopee.com.br/3VmSFnOUcg");
        UnifiedOffer validShopeEe = shopeeOffer("19899586753", "https://shope.ee/shortOk1");
        UnifiedOffer insecureHttp = shopeeOffer("BAD-1", "http://s.shopee.com.br/3VmSFnOUcg");
        UnifiedOffer plainProductUrl = shopeeOffer("BAD-2", "https://shopee.com.br/product/1242044379/18699254225");
        UnifiedOffer fakeUtmUrl = shopeeOffer("BAD-3", "https://shopee.com.br/product/1/2?utm_source=shopee_affiliate&sub_id=x");
        UnifiedOffer evilHost = shopeeOffer("BAD-4", "https://evil.example.com/abc");
        UnifiedOffer metadataSsrf = shopeeOffer("BAD-5", "https://169.254.169.254/latest");

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome outcome = client.dispatchBatch(
                List.of(validShortBr, insecureHttp, plainProductUrl, fakeUtmUrl, evilHost, metadataSsrf, validShopeEe),
                "corr-shp-guard");

        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.sentOffersCount()).isEqualTo(2);

        RestClient.Builder emptyBuilder = RestClient.builder();
        MockRestServiceServer emptyServer = MockRestServiceServer.bindTo(emptyBuilder).build();
        FilterServiceClient emptyClient = new FilterServiceClient(properties, emptyBuilder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome skipped = emptyClient.dispatchBatch(List.of(plainProductUrl, evilHost), "corr-shp-skip");
        emptyServer.verify();
        assertThat(skipped.status()).isEqualTo("SKIPPED_EMPTY_OR_ALREADY_SEEN");
        assertThat(skipped.sentOffersCount()).isZero();
    }

    @Test
    void deveAceitarEReconstruirUniversalLinkShopeeQuandoAffiliateIdConfiguradoEExcluirMaliciosos() {
        properties.getRetailers().getShopee().setAffiliateId("18334641346");
        properties.getRetailers().getShopee().setSubId("achovitrine");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String okResp = """
                {
                  "batchId": "b-shp-sitestripe",
                  "processedAt": "2026-10-29T23:50:02Z",
                  "summary": { "received": 3, "approved": 3, "rejected": 0 },
                  "results": []
                }
                """;
        server.expect(requestTo("http://localhost:8081/api/v1/filter/offers:evaluate-batch"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Correlation-Id", "corr-shp-sitestripe"))
                .andExpect(jsonPath("$.offers.length()").value(3))
                .andExpect(jsonPath("$.offers[0].urlAffiliate").value(containsString("https://s.shopee.com.br/an_redir")))
                .andExpect(jsonPath("$.offers[1].urlAffiliate").value(containsString("affiliate_id=18334641346")))
                .andExpect(jsonPath("$.offers[2].urlAffiliate").value(containsString("affiliate_id=18334641346")))
                .andRespond(withSuccess(okResp, MediaType.APPLICATION_JSON));

        String validUniversal = "https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fproduct%2F100%2F111&affiliate_id=18334641346&sub_id=achovitrine";
        UnifiedOffer universalOffer = shopeeOffer("111", validUniversal);
        UnifiedOffer missingAffiliateOffer = shopeeOffer("222", null);
        UnifiedOffer otherAffUniversal = shopeeOffer("333",
                "https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fproduct%2F100%2F333&affiliate_id=99999999999");

        // Links maliciosos ou inválidos continuam sendo EXCLUÍDOS mesmo com affiliateId configurado
        UnifiedOffer ssrfOriginInUniversal = shopeeOffer("BAD-SSRF",
                "https://s.shopee.com.br/an_redir?origin_link=http%3A%2F%2F169.254.169.254%2Flatest&affiliate_id=18334641346");
        UnifiedOffer fakeUtm = shopeeOffer("BAD-UTM",
                "https://shopee.com.br/product/100/444?utm_source=shopee_affiliate");
        UnifiedOffer evilHost = shopeeOffer("BAD-EVIL",
                "https://evil.example.com/item");
        UnifiedOffer insecureHttp = shopeeOffer("BAD-HTTP",
                "http://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fproduct%2F100%2F555&affiliate_id=18334641346");

        FilterServiceClient client = new FilterServiceClient(properties, builder, fixedClock, "catalogo-promocoes");
        FilterDispatchOutcome outcome = client.dispatchBatch(
                List.of(universalOffer, ssrfOriginInUniversal, missingAffiliateOffer, fakeUtm, evilHost, insecureHttp, otherAffUniversal),
                "corr-shp-sitestripe");

        server.verify();
        assertThat(outcome.status()).isEqualTo("SENT");
        assertThat(outcome.sentOffersCount()).isEqualTo(3);
    }

    private UnifiedOffer shopeeOffer(String externalId, String urlAffiliate) {
        Instant now = fixedClock.instant();
        return new UnifiedOffer(
                "shp-" + externalId,
                RetailerId.SHOPEE,
                "SHOPEE_CURATED",
                DataSourceMode.REAL,
                externalId,
                null,
                "SKU-" + externalId,
                "Produto Shopee " + externalId,
                "https://shopee.com.br/product/100/" + externalId,
                urlAffiliate,
                "https://down-br.img.susercontent.com/file/test",
                sampleOffer().pricing(),
                null,
                new UnifiedOffer.Category(null, "esporte-e-lazer"),
                sampleOffer().rating(),
                sampleOffer().seller(),
                null,
                new UnifiedOffer.Stock(true, null),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(86400)),
                "sha256:shp" + externalId
        );
    }

    private UnifiedOffer amazonOffer(String externalId, String urlOriginal, String urlAffiliate) {
        Instant now = fixedClock.instant();
        return new UnifiedOffer(
                "amz-" + externalId,
                RetailerId.AMAZON,
                "AMAZON_CREATORS_API",
                DataSourceMode.REAL,
                externalId,
                null,
                "SKU-" + externalId,
                "Produto Amazon " + externalId,
                urlOriginal,
                urlAffiliate,
                "https://m.media-amazon.com/images/I/test.jpg",
                sampleOffer().pricing(),
                null,
                new UnifiedOffer.Category(null, "tecnologia"),
                sampleOffer().rating(),
                new UnifiedOffer.Seller("AMAZON_BR", "Amazon.com.br", true, "PRIME"),
                sampleOffer().shipping(),
                sampleOffer().stock(),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(21600)),
                "sha256:amz" + externalId
        );
    }

    private UnifiedOffer offerForStore(RetailerId retailer, String externalId) {
        Instant now = fixedClock.instant();
        String affiliateUrl = retailer == RetailerId.SHOPEE
                ? "https://s.shopee.com.br/chunk" + externalId
                : "https://loja.example.com/aff/" + externalId;
        return new UnifiedOffer(
                "id-" + externalId,
                retailer,
                retailer.name() + "_API",
                DataSourceMode.REAL,
                externalId,
                null,
                "SKU-" + externalId,
                "Produto " + externalId,
                "https://loja.example.com/p/" + externalId,
                affiliateUrl,
                "https://cdn.example.com/img.jpg",
                sampleOffer().pricing(),
                null,
                new UnifiedOffer.Category(null, "informatica"),
                sampleOffer().rating(),
                sampleOffer().seller(),
                sampleOffer().shipping(),
                sampleOffer().stock(),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(21600)),
                "sha256:" + externalId
        );
    }

    private UnifiedOffer sampleOffer() {
        Instant now = fixedClock.instant();
        return new UnifiedOffer(
                "0192d8f4-7a10-7b2c-9d3e-4f5a6b7c8d9e",
                RetailerId.SHOPEE,
                "SHOPEE_OPEN_API",
                DataSourceMode.REAL,
                "2481920391",
                "7891234567890",
                "EAN-7891234567890",
                "Apple iPhone 15 128GB Preto 5G",
                "https://shopee.com.br/product/123456/2481920391",
                "https://s.shopee.com.br/4f9aBcDeFg",
                "https://cf.shopee.com.br/file/iphone15.jpg",
                new UnifiedOffer.Pricing(
                        "BRL",
                        new BigDecimal("4299.00"),
                        new BigDecimal("5499.00"),
                        new BigDecimal("1200.00"),
                        new BigDecimal("21.82"),
                        "10x de R$ 429,90",
                        new BigDecimal("4099.00"),
                        false,
                        new BigDecimal("0.00")
                ),
                null,
                new UnifiedOffer.Category("100013", "SMARTPHONES"),
                new UnifiedOffer.Rating(new BigDecimal("4.9"), 1420, 3850),
                new UnifiedOffer.Seller("123456", "Apple Loja Oficial", true, "OFFICIAL_MALL"),
                new UnifiedOffer.Shipping(true, new BigDecimal("0.00"), "FULL"),
                new UnifiedOffer.Stock(true, 42),
                new UnifiedOffer.Timestamps(now, now.plusSeconds(21600)),
                "sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
        );
    }
}

