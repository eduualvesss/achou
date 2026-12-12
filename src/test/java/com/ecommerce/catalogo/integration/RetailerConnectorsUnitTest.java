package com.ecommerce.catalogo.integration;

import com.ecommerce.catalogo.controller.dto.AmazonSiteStripeOfferRequest;
import com.ecommerce.catalogo.controller.dto.ShopeeAffiliateOfferRequest;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.RetailerConnector;
import com.ecommerce.catalogo.integration.connector.impl.*;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RetailerConnectorsUnitTest {

    private IntegrationProperties properties;
    private Clock fixedClock;
    private ObjectMapper objectMapper;
    private ConnectorResilienceExecutor resilience;
    private PriceAndCurrencyNormalizer normalizer;
    private OfferDeduplicator deduplicator;

    @BeforeEach
    void setUp() {
        properties = new IntegrationProperties();
        fixedClock = Clock.fixed(Instant.parse("2026-10-29T23:00:00Z"), ZoneOffset.UTC);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        resilience = new ConnectorResilienceExecutor(properties, fixedClock, ms -> {});
        normalizer = new PriceAndCurrencyNormalizer(properties);
        deduplicator = new OfferDeduplicator(properties, fixedClock);
    }

    @Test
    void deveBloquearBuscaSemCredenciaisQuandoSandboxDesativadoNuncaGerandoDadosFalsos() {
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setCuratedCatalogEnabled(false);
        properties.getRetailers().getShopee().setAppId("");
        properties.getRetailers().getShopee().setAppSecret("");

        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper);

        assertThat(connector.checkHealth().operationalStatus()).isEqualTo("MISSING_CREDENTIALS");
        SearchCriteria criteria = new SearchCriteria("iphone", null, null, null, Set.of(), true, 1, 10);
        assertThatThrownBy(() -> connector.search(criteria))
                .isInstanceOf(ConnectorConfigurationException.class)
                .hasMessageContaining("sandboxMode=false");
    }

    @Test
    void shopeeConnectorDeveAssinarRequisicaoSha256ENormalizarRespostaRealGraphQl() {
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setAppId("150099");
        properties.getRetailers().getShopee().setAppSecret("segredo-teste-shopee");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String recordedShopeeResponse = """
                {
                  "data": {
                    "productOfferV2": {
                      "nodes": [
                        {
                          "itemId": "5544332211",
                          "productName": "Console PlayStation 5 Slim Digital 1TB Branco",
                          "price": "3399.00",
                          "priceMin": "3399.00",
                          "priceMax": "3399.00",
                          "priceDiscountRate": "20",
                          "imageUrl": "https://cf.shopee.com.br/file/ps5slim.jpg",
                          "productLink": "https://shopee.com.br/product/888/5544332211",
                          "offerLink": "https://s.shopee.com.br/afiliadoPs5",
                          "shopId": "888",
                          "shopName": "PlayStation Loja Oficial",
                          "shopType": "1",
                          "ratingStar": "4.9",
                          "sales": 2100,
                          "periodEndTime": 1800000000
                        }
                      ]
                    }
                  }
                }
                """;

        server.expect(requestTo("https://open-api.affiliate.shopee.com.br/graphql"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", startsWith("SHA256 Credential=150099, Timestamp=1793314800, Signature=")))
                .andExpect(content().string(containsString("productOfferV2")))
                .andRespond(withSuccess(recordedShopeeResponse, MediaType.APPLICATION_JSON));

        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("ps5", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.retailer()).isEqualTo(RetailerId.SHOPEE);
        assertThat(offer.dataSourceMode()).isEqualTo(DataSourceMode.REAL);
        assertThat(offer.externalId()).isEqualTo("5544332211");
        assertThat(offer.urlAffiliate()).isEqualTo("https://s.shopee.com.br/afiliadoPs5");
        assertThat(offer.pricing().currentPrice()).isEqualByComparingTo("3399.00");
        assertThat(offer.pricing().originalPrice()).isEqualByComparingTo("4248.75");
        assertThat(offer.pricing().discountPercentage()).isEqualByComparingTo("20.00");
        assertThat(offer.seller().isOfficialStore()).isTrue();
    }

    @Test
    void aliExpressConnectorDeveAssinarHmacSha256ECalcularImpostoRemessaConformeECupom() {
        properties.getRetailers().getAliexpress().setEnabled(true);
        properties.getRetailers().getAliexpress().setSandboxMode(false);
        properties.getRetailers().getAliexpress().setAppKey("33001122");
        properties.getRetailers().getAliexpress().setAppSecret("segredo-ali-hmac");
        properties.getRetailers().getAliexpress().setTrackingId("canal_br");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String recordedAliResponse = """
                {
                  "aliexpress_affiliate_product_query_response": {
                    "resp_result": {
                      "result": {
                        "products": {
                          "product": [
                            {
                              "product_id": "1005009001001",
                              "product_title": "Mini Projetor Portatil Full HD WiFi 6",
                              "target_sale_price": "220.00",
                              "target_original_price": "380.00",
                              "target_sale_price_currency": "BRL",
                              "product_main_image_url": "https://ae01.alicdn.com/kf/projetor.jpg",
                              "product_detail_url": "https://pt.aliexpress.com/item/1005009001001.html",
                              "promotion_link": "https://s.click.aliexpress.com/e/_corteReal",
                              "evaluate_rate": "95.0%",
                              "lastest_volume": 920,
                              "shop_id": "7711",
                              "promo_code_info": {
                                "promo_code": "PROJ25",
                                "code_value": "25.00"
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                }
                """;

        server.expect(requestTo("https://api-sg.aliexpress.com/sync"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("method=aliexpress.affiliate.product.query")))
                .andExpect(content().string(containsString("sign=")))
                .andRespond(withSuccess(recordedAliResponse, MediaType.APPLICATION_JSON));

        AliExpressConnector connector = new AliExpressConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("projetor", null, null, null, Set.of(RetailerId.ALIEXPRESS), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.dataSourceMode()).isEqualTo(DataSourceMode.REAL);
        assertThat(offer.pricing().isInternational()).isTrue();
        assertThat(offer.pricing().currentPrice()).isEqualByComparingTo("220.00");
        assertThat(offer.pricing().estimatedImportTax()).isGreaterThan(new BigDecimal("90.00"));
        assertThat(offer.coupon()).isNotNull();
        assertThat(offer.coupon().code()).isEqualTo("PROJ25");
        assertThat(offer.urlAffiliate()).isEqualTo("https://s.click.aliexpress.com/e/_corteReal");
    }

    @Test
    void mercadoLivreConnectorDeveRenovarTokenOAuth2Em401EExtrairGtinEImagemHd() {
        IntegrationProperties.MercadoLivre cfg = properties.getRetailers().getMercadolivre();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setAccessToken("token-expirado");
        cfg.setClientId("ml-client");
        cfg.setClientSecret("ml-secret");
        cfg.setRefreshToken("ml-refresh-valido");
        cfg.setAffiliateTool("998877");
        cfg.setAffiliateWord("canal_telegram");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        // 1ª chamada com token expirado retorna 401
        server.expect(requestTo(startsWith("https://api.mercadolibre.com/sites/MLB/search")))
                .andExpect(header("Authorization", "Bearer token-expirado"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        // Renovação automática OAuth 2.0 via refresh_token
        server.expect(requestTo("https://api.mercadolibre.com/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("grant_type=refresh_token")))
                .andRespond(withSuccess("{\"access_token\":\"token-renovado-ok\"}", MediaType.APPLICATION_JSON));

        // 2ª chamada com token renovado retorna 200
        String recordedMlbResponse = """
                {
                  "results": [
                    {
                      "id": "MLB40506070",
                      "title": "Smart TV LG OLED evo C4 55 4K",
                      "price": 5499.00,
                      "original_price": 7999.00,
                      "currency_id": "BRL",
                      "available_quantity": 9,
                      "sold_quantity": 150,
                      "permalink": "https://produto.mercadolivre.com.br/MLB-40506070-smart-tv-lg",
                      "thumbnail": "http://http2.mlstatic.com/D_12345-I.jpg",
                      "official_store_id": 190,
                      "shipping": { "free_shipping": true, "logistic_type": "fulfillment" },
                      "seller": { "id": 500, "nickname": "LG_OFICIAL" },
                      "attributes": [ { "id": "GTIN", "value_name": "7893299912345" } ]
                    }
                  ]
                }
                """;

        server.expect(requestTo(startsWith("https://api.mercadolibre.com/sites/MLB/search")))
                .andExpect(header("Authorization", "Bearer token-renovado-ok"))
                .andRespond(withSuccess(recordedMlbResponse, MediaType.APPLICATION_JSON));

        MercadoLivreConnector connector = new MercadoLivreConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("oled", null, null, null, Set.of(RetailerId.MERCADO_LIVRE), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.eanGtin()).isEqualTo("7893299912345");
        assertThat(offer.skuCanonical()).isEqualTo("EAN-7893299912345");
        assertThat(offer.imageUrl()).isEqualTo("https://http2.mlstatic.com/D_12345-O.jpg");
        assertThat(offer.urlAffiliate()).contains("matt_tool=998877").contains("matt_word=canal_telegram");
        assertThat(offer.shipping().fulfillmentType()).isEqualTo("FULL");
    }

    @Test
    void amazonConnectorDeveAutenticarOAuth2CreatorsApiENormalizarOfertaPrime() {
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setCredentialId("amz-cred-id");
        cfg.setCredentialSecret("amz-cred-secret");
        cfg.setPartnerTag("minhaloja-20");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.amazon.com/auth/o2/token"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"amz-bearer-123\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));

        String recordedAmazonResponse = """
                {
                  "SearchResult": {
                    "Items": [
                      {
                        "ASIN": "B09V3KXJPB",
                        "DetailPageURL": "https://www.amazon.com.br/dp/B09V3KXJPB?tag=minhaloja-20",
                        "ItemInfo": {
                          "Title": { "DisplayValue": "Apple AirPods Pro 2a Geracao USB-C" },
                          "ExternalIds": { "EANs": { "DisplayValues": [ "0195949052484" ] } }
                        },
                        "Images": { "Primary": { "Large": { "URL": "https://m.media-amazon.com/images/I/airpods.jpg" } } },
                        "Offers": {
                          "Listings": [
                            {
                              "Price": { "Amount": 1699.00, "Currency": "BRL" },
                              "SavingBasis": { "Amount": 2599.00 },
                              "Availability": { "Message": "Em estoque" },
                              "DeliveryInfo": { "IsFreeShippingEligible": true }
                            }
                          ]
                        }
                      }
                    ]
                  }
                }
                """;

        server.expect(requestTo("https://affiliate-program.amazon.com/creatorsapi/v1/searchItems"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer amz-bearer-123"))
                .andExpect(header("X-Amz-Marketplace", "www.amazon.com.br"))
                .andRespond(withSuccess(recordedAmazonResponse, MediaType.APPLICATION_JSON));

        AmazonConnector connector = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("airpods", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 5));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.externalId()).isEqualTo("B09V3KXJPB");
        assertThat(offer.eanGtin()).isEqualTo("0195949052484");
        assertThat(offer.urlAffiliate()).isEqualTo("https://www.amazon.com.br/dp/B09V3KXJPB?tag=minhaloja-20");
        assertThat(offer.pricing().currentPrice()).isEqualByComparingTo("1699.00");
        assertThat(offer.pricing().originalPrice()).isEqualByComparingTo("2599.00");
    }

    @Test
    void lomadeeConnectorDeveConsultarMagaluComHeaderApiKeyENormalizarPrecoPixEDeeplink() {
        properties.getLomadee().setApiKey("lomadee-key-xyz");
        properties.getLomadee().setSourceId("3819201");
        IntegrationProperties.LomadeeStore magaluCfg = properties.getRetailers().getMagalu();
        magaluCfg.setEnabled(true);
        magaluCfg.setSandboxMode(false);

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String recordedLomadeeResponse = """
                {
                  "data": [
                    {
                      "id": "MGLU-23551100",
                      "ean": "7891122334455",
                      "name": "Cafeteira Expresso Nespresso Vertuo Pop Preta",
                      "price": "449.90",
                      "priceFrom": "699.90",
                      "pixPrice": "404.91",
                      "originalUrl": "https://www.magazineluiza.com.br/p/23551100",
                      "link": "https://redir.lomadee.com/v2/deeplink?id=23551100",
                      "thumbnail": "https://a-static.mlcdn.com.br/nespresso.jpg",
                      "available": true,
                      "freeShipping": true,
                      "couponCode": "CAFE10"
                    }
                  ]
                }
                """;

        server.expect(requestTo(startsWith("https://api.lomadee.com.br/affiliate/products")))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("x-api-key", "lomadee-key-xyz"))
                .andRespond(withSuccess(recordedLomadeeResponse, MediaType.APPLICATION_JSON));

        RetailerConnector magaluConnector = new LomadeeRetailerConnector(
                RetailerId.MAGALU, magaluCfg, properties, resilience, normalizer, deduplicator,
                fixedClock, builder.build(), objectMapper);

        List<UnifiedOffer> offers = magaluConnector.search(
                new SearchCriteria("nespresso", null, null, null, Set.of(RetailerId.MAGALU), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.retailer()).isEqualTo(RetailerId.MAGALU);
        assertThat(offer.pricing().pixOrCashPrice()).isEqualByComparingTo("404.91");
        assertThat(offer.coupon().code()).isEqualTo("CAFE10");
        assertThat(offer.urlAffiliate()).isEqualTo("https://redir.lomadee.com/v2/deeplink?id=23551100");
    }

    @Test
    void vtexPublicConnectorDeveAceitarHttp206FiltrarGarantiaExtrairPixParcelasEConverterSentinelaEstoque() {
        IntegrationProperties.VtexStore samsungCfg = properties.getRetailers().getSamsung();
        samsungCfg.setEnabled(true);
        samsungCfg.setSandboxMode(false);
        samsungCfg.setBaseUrl("https://shop.samsung.com/br");
        samsungCfg.setDefaultCategory("CELULARES");
        samsungCfg.setOfficialSellerName("Samsung Loja Oficial");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String vtexResponse = """
                [
                  {
                    "productId": "999001",
                    "productName": "Garantia Estendida Smartphone 12 meses",
                    "link": "/garantia-estendida/p",
                    "items": [
                      {
                        "itemId": "1",
                        "sellers": [{ "sellerDefault": true, "commertialOffer": { "Price": 99.90, "ListPrice": 299.90, "AvailableQuantity": 100, "IsAvailable": true } }]
                      }
                    ]
                  },
                  {
                    "productId": "9531",
                    "productName": "Tablet Samsung Galaxy Tab S10 Lite WiFi 256GB",
                    "link": "http://shop.samsung.com.br/galaxy-tab-s10-lite-256gb-wifi/p",
                    "categories": ["/Mobile/Tablet/Galaxy Tab S/"],
                    "items": [
                      {
                        "itemId": "11933",
                        "ean": "7892509145176",
                        "images": [{ "imageUrl": "http://samsungbrshop.vteximg.com.br/arquivos/ids/281258/tab.jpg" }],
                        "sellers": [
                          {
                            "sellerId": "1",
                            "sellerDefault": true,
                            "commertialOffer": {
                              "Price": 3199.00,
                              "ListPrice": 4099.00,
                              "AvailableQuantity": 99999,
                              "IsAvailable": true,
                              "Installments": [
                                { "Value": 177.72, "InterestRate": 0, "NumberOfInstallments": 18, "PaymentSystemName": "Visa" },
                                { "Value": 2943.08, "TotalValuePlusInterestRate": 2943.08, "InterestRate": 0, "NumberOfInstallments": 1, "PaymentSystemName": "Pix", "PaymentSystemGroupName": "instantPaymentPaymentGroup" }
                              ]
                            }
                          }
                        ]
                      }
                    ]
                  }
                ]
                """;

        server.expect(requestTo(startsWith("https://shop.samsung.com/br/api/catalog_system/pub/products/search")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.PARTIAL_CONTENT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(vtexResponse));

        VtexPublicRetailerConnector connector = new VtexPublicRetailerConnector(
                RetailerId.SAMSUNG, samsungCfg, properties, resilience, normalizer, deduplicator,
                fixedClock, builder.build(), objectMapper);

        assertThat(connector.checkHealth().operationalStatus()).isEqualTo("UP_REAL");

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.SAMSUNG), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(1);
        UnifiedOffer offer = offers.get(0);
        assertThat(offer.retailer()).isEqualTo(RetailerId.SAMSUNG);
        assertThat(offer.dataSourceMode()).isEqualTo(DataSourceMode.REAL);
        assertThat(offer.externalId()).isEqualTo("9531");
        assertThat(offer.eanGtin()).isEqualTo("7892509145176");
        assertThat(offer.category().canonicalCategory()).isEqualTo("tecnologia");
        assertThat(offer.pricing().currentPrice()).isEqualByComparingTo("3199.00");
        assertThat(offer.pricing().originalPrice()).isEqualByComparingTo("4099.00");
        assertThat(offer.pricing().pixOrCashPrice()).isEqualByComparingTo("2943.08");
        assertThat(offer.pricing().installmentText()).isEqualTo("18x de R$ 177,72 sem juros");
        assertThat(offer.imageUrl()).startsWith("https://");
        assertThat(offer.urlOriginal()).startsWith("https://");
        assertThat(offer.urlAffiliate()).contains("utm_source=acho");
        assertThat(offer.seller().isOfficialStore()).isTrue();
        assertThat(offer.stock().inStock()).isTrue();
        assertThat(offer.stock().availableQuantity()).isNull();
    }

    @Test
    void vtexPublicConnectorDeveDescomprimirRespostaGzip() throws Exception {
        IntegrationProperties.VtexStore samsungCfg = properties.getRetailers().getSamsung();
        samsungCfg.setEnabled(true);
        samsungCfg.setSandboxMode(false);
        samsungCfg.setBaseUrl("https://shop.samsung.com/br");
        samsungCfg.setDefaultCategory("CELULARES");
        samsungCfg.setOfficialSellerName("Samsung Loja Oficial");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String jsonPayload = """
                [
                  {
                    "productId": "777",
                    "productName": "Smartphone Samsung Galaxy A55 5G",
                    "link": "/galaxy-a55/p",
                    "items": [
                      {
                        "itemId": "7771",
                        "ean": "7892509149999",
                        "images": [{ "imageUrl": "https://samsungbrshop.vteximg.com.br/a55.jpg" }],
                        "sellers": [{ "sellerDefault": true, "commertialOffer": { "Price": 1799.00, "ListPrice": 2699.00, "AvailableQuantity": 15, "IsAvailable": true } }]
                      }
                    ]
                  }
                ]
                """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
        }

        server.expect(requestTo(startsWith("https://shop.samsung.com/br/api/catalog_system/pub/products/search")))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Accept-Encoding", "identity"))
                .andRespond(withSuccess(baos.toByteArray(), MediaType.APPLICATION_JSON));

        VtexPublicRetailerConnector connector = new VtexPublicRetailerConnector(
                RetailerId.SAMSUNG, samsungCfg, properties, resilience, normalizer, deduplicator,
                fixedClock, builder.build(), objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.SAMSUNG), true, 1, 5));

        server.verify();
        assertThat(offers).hasSize(1);
        assertThat(offers.get(0).externalId()).isEqualTo("777");
        assertThat(offers.get(0).pricing().currentPrice()).isEqualByComparingTo("1799.00");
    }

    @Test
    void kabumHybridConnectorDeveUsarCatalogoPublicoSemChavesELomadeeQuandoConfigurada() {
        IntegrationProperties.LomadeeStore kabumCfg = properties.getRetailers().getKabum();
        kabumCfg.setEnabled(true);
        kabumCfg.setSandboxMode(false);
        properties.getLomadee().setApiKey("");
        properties.getLomadee().setSourceId("");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String publicJson = """
                {
                  "data": [
                    {
                      "id": "907600",
                      "attributes": {
                        "title": "Fonte Gigabyte P650G PG5 650W 80 Plus Gold",
                        "menu": "Hardware/Fontes",
                        "price": 450.00,
                        "old_price": 499.90,
                        "price_with_discount": 359.90,
                        "available": true,
                        "is_marketplace": false,
                        "stock": 393,
                        "average_of_ratings": 0,
                        "number_of_ratings": 0,
                        "max_installment": "10x de R$ 45,00",
                        "product_link": "fonte-gigabyte-p650g-650w",
                        "photos": { "g": ["https://images.kabum.com.br/produtos/fotos/907600/fonte_g.jpg"] },
                        "offer": {
                          "price": 399.90,
                          "price_with_discount": 349.90,
                          "quantity_available": 50,
                          "ends_at": 4000000000
                        }
                      }
                    }
                  ]
                }
                """;
        server.expect(requestTo(startsWith("https://servicespub.prod.api.aws.grupokabum.com.br/catalog/v2/products")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(publicJson, MediaType.APPLICATION_JSON));

        KabumHybridConnector connector = new KabumHybridConnector(
                kabumCfg, properties, resilience, normalizer, deduplicator, fixedClock, builder.build(), objectMapper);

        assertThat(connector.hasRealCredentials()).isTrue();
        List<UnifiedOffer> publicOffers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.KABUM), true, 1, 10));
        server.verify();
        assertThat(publicOffers).hasSize(1);
        UnifiedOffer o = publicOffers.get(0);
        assertThat(o.retailer()).isEqualTo(RetailerId.KABUM);
        assertThat(o.connectorSource()).isEqualTo("KABUM_PUBLIC_CATALOG");
        assertThat(o.seller().isOfficialStore()).isTrue();
        assertThat(o.rating()).isNull();
        assertThat(o.pricing().currentPrice()).isEqualByComparingTo("349.90");
        assertThat(o.pricing().originalPrice()).isEqualByComparingTo("499.90");
        assertThat(o.urlAffiliate()).contains("utm_source=acho");

        // Com chaves Lomadee preenchidas, prioriza Lomadee v3
        properties.getLomadee().setApiKey("lom-key");
        properties.getLomadee().setSourceId("lom-src");
        RestClient.Builder lomBuilder = RestClient.builder();
        MockRestServiceServer lomServer = MockRestServiceServer.bindTo(lomBuilder).build();
        lomServer.expect(requestTo(startsWith("https://api.lomadee.com.br/affiliate/products")))
                .andExpect(header("x-api-key", "lom-key"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));
        KabumHybridConnector lomConnector = new KabumHybridConnector(
                kabumCfg, properties, resilience, normalizer, deduplicator, fixedClock, lomBuilder.build(), objectMapper);
        lomConnector.search(new SearchCriteria("", null, null, null, Set.of(RetailerId.KABUM), true, 1, 5));
        lomServer.verify();
    }

    @Test
    void americanasHybridConnectorDeveDistinguirVendedorOficialVsTerceiroNoModoPublico() {
        IntegrationProperties.LomadeeStore amCfg = properties.getRetailers().getAmericanas();
        amCfg.setEnabled(true);
        amCfg.setSandboxMode(false);
        properties.getLomadee().setApiKey("");
        properties.getLomadee().setSourceId("");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String vtexJson = """
                [
                  {
                    "productId": "5001",
                    "productName": "Cafeteira Expresso Oster PrimaLatte",
                    "link": "https://www.americanas.com.br/cafeteira-oster/p",
                    "items": [
                      {
                        "itemId": "50011",
                        "images": [{ "imageUrl": "https://images-americanas.b2w.io/produtos/5001.jpg" }],
                        "sellers": [{
                          "sellerDefault": true,
                          "sellerName": "AMERICANAS SA",
                          "commertialOffer": { "Price": 699.00, "ListPrice": 999.00, "AvailableQuantity": 15, "IsAvailable": true }
                        }]
                      }
                    ]
                  },
                  {
                    "productId": "5002",
                    "productName": "Teclado Gamer Mecanico RGB",
                    "link": "https://www.americanas.com.br/teclado-rgb/p",
                    "items": [
                      {
                        "itemId": "50022",
                        "images": [{ "imageUrl": "https://images-americanas.b2w.io/produtos/5002.jpg" }],
                        "sellers": [{
                          "sellerDefault": true,
                          "sellerName": "Loja Parceira Terceira",
                          "commertialOffer": { "Price": 199.00, "ListPrice": 299.00, "AvailableQuantity": 8, "IsAvailable": true }
                        }]
                      }
                    ]
                  }
                ]
                """;
        server.expect(requestTo(startsWith("https://www.americanas.com.br/api/catalog_system/pub/products/search")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(vtexJson, MediaType.APPLICATION_JSON));

        AmericanasHybridConnector connector = new AmericanasHybridConnector(
                amCfg, properties, resilience, normalizer, deduplicator, fixedClock, builder.build(), objectMapper);

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.AMERICANAS), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(2);
        assertThat(offers.get(0).seller().isOfficialStore()).isTrue();
        assertThat(offers.get(0).seller().name()).isEqualTo("AMERICANAS SA");
        assertThat(offers.get(1).seller().isOfficialStore()).isFalse();
        assertThat(offers.get(1).seller().name()).isEqualTo("Loja Parceira Terceira");
    }

    @Test
    void amazonConnectorDeveExtrairAsinGerarBuscaSiteStripeEMontarOfertaCompartilhavelComTagAchou() {
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        cfg.setPartnerTag("achoupromo0f-20");

        java.util.List<Integer> requestedPages = new java.util.ArrayList<>();
        AmazonConnector connector = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper) {
            @Override
            protected List<UnifiedOffer> searchPublicSiteStripe(String query, int maxItems, int page) {
                requestedPages.add(page);
                return List.of();
            }

            @Override
            protected Optional<LiveAmazonSnapshot> fetchLiveSnapshot(String canonicalUrl, Instant fetchedAt) {
                return Optional.empty();
            }
        };

        assertThat(connector.getEffectivePartnerTag()).isEqualTo("achoupromo0f-20");
        assertThat(connector.extractAsin("B09V3KXJPB")).contains("B09V3KXJPB");
        assertThat(connector.extractAsin("https://www.amazon.com.br/dp/B0CS5XYZ99/ref=sr_1_1?tag=outra-20"))
                .contains("B0CS5XYZ99");

        assertThat(connector.buildSiteStripeSearchUrl("fone bluetooth"))
                .isEqualTo("https://www.amazon.com.br/s?k=fone+bluetooth&tag=achoupromo0f-20&linkCode=ll1&language=pt_BR");
        assertThat(connector.buildSiteStripeSearchUrl(""))
                .isEqualTo("https://www.amazon.com.br/gp/goldbox?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR");
        assertThat(connector.buildSiteStripeSearchUrl("B09V3KXJPB"))
                .isEqualTo("https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR");
        assertThat(connector.buildSiteStripeSearchUrl("https://www.amazon.com.br/dp/B0CS5XYZ99?tag=antiga-20&ref=sr_1_1"))
                .isEqualTo("https://www.amazon.com.br/dp/B0CS5XYZ99?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR");
        assertThat(connector.buildSiteStripeSearchUrl("https://amzn.to/4abcdef"))
                .isEqualTo("https://amzn.to/4abcdef");

        AmazonSiteStripeOfferRequest req = new AmazonSiteStripeOfferRequest(
                "https://www.amazon.com.br/dp/B09V3KXJPB?ref=dl",
                null,
                "Apple AirPods Pro (2ª geração) USB-C",
                new BigDecimal("1599.00"),
                new BigDecimal("2199.00"),
                "https://m.media-amazon.com/images/I/airpods.jpg",
                "AUDIO",
                true,
                true,
                new BigDecimal("4.9"),
                450,
                true
        );

        UnifiedOffer offer = connector.buildSiteStripeOffer(req);
        assertThat(offer.retailer()).isEqualTo(RetailerId.AMAZON);
        assertThat(offer.connectorSource()).isEqualTo("AMAZON_SITESTRIPE");
        assertThat(offer.dataSourceMode()).isEqualTo(DataSourceMode.REAL);
        assertThat(offer.externalId()).isEqualTo("B09V3KXJPB");
        assertThat(offer.urlAffiliate()).isEqualTo("https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR");
        assertThat(offer.seller().isOfficialStore()).isTrue();
        assertThat(offer.pricing().discountPercentage()).isEqualByComparingTo("27.29");

        AmazonSiteStripeOfferRequest invalidHost = new AmazonSiteStripeOfferRequest(
                "https://evil.example.com/dp/B09V3KXJPB",
                null,
                "Teste",
                new BigDecimal("100.00"),
                null,
                null,
                null,
                true,
                true,
                null,
                null,
                true
        );
        assertThatThrownBy(() -> connector.buildSiteStripeOffer(invalidHost))
                .isInstanceOf(RegraDeNegocioException.class);

        AmazonSiteStripeOfferRequest req1212 = new AmazonSiteStripeOfferRequest(
                "B09B8XVSDP",
                null,
                "Echo Dot Smart speaker",
                new BigDecimal("389.00"),
                new BigDecimal("649.00"),
                "https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg",
                "tecnologia",
                true,
                true,
                new BigDecimal("4.8"),
                14200,
                true,
                null,
                null,
                null,
                null,
                "12.12"
        );
        assertThat(connector.buildSiteStripeOffer(req1212).connectorSource()).isEqualTo("AMAZON_SITESTRIPE_12_12");
    }

    @Test
    void amazonConnectorSemCreatorsApiDeveServirBoxesSiteStripeComTagAchouEFiltrarPorTermo() {
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setCredentialId("");
        cfg.setCredentialSecret("");
        cfg.setPartnerTag("achoupromo0f-20");

        java.util.List<Integer> requestedPages = new java.util.ArrayList<>();
        AmazonConnector connector = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper) {
            @Override
            protected List<UnifiedOffer> searchPublicSiteStripe(String query, int maxItems, int page) {
                requestedPages.add(page);
                return List.of();
            }

            @Override
            protected Optional<LiveAmazonSnapshot> fetchLiveSnapshot(String canonicalUrl, Instant fetchedAt) {
                return Optional.empty();
            }
        };

        assertThat(connector.hasRealCredentials()).isTrue();
        assertThat(connector.hasCreatorsApiCredentials()).isFalse();

        List<UnifiedOffer> allBoxes = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 12));
        assertThat(allBoxes).hasSize(12);
        assertThat(allBoxes).allSatisfy(o -> {
            assertThat(o.retailer()).isEqualTo(RetailerId.AMAZON);
            assertThat(o.connectorSource()).isEqualTo("AMAZON_SITESTRIPE");
            assertThat(o.dataSourceMode()).isEqualTo(DataSourceMode.REAL);
            assertThat(o.seller().isOfficialStore()).isTrue();
            assertThat(o.imageUrl()).startsWith("https://m.media-amazon.com/images/I/");
            assertThat(o.urlAffiliate()).contains("tag=achoupromo0f-20").contains("linkCode=ll1").contains("language=pt_BR");
        });

        List<UnifiedOffer> echoOnly = connector.search(
                new SearchCriteria("Echo", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 12));
        assertThat(echoOnly).hasSize(2);
        assertThat(echoOnly).allMatch(o -> o.title().contains("Echo"));
        assertThat(connector.getOffer("B09B8XVSDP")).isPresent();

        assertThat(AmazonConnector.extractProductImageFromHtml(
                "<meta property=\"og:image\" content=\"https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg\">"))
                .isEqualTo("https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg");
        assertThat(AmazonConnector.extractProductImageFromHtml(
                "<img id=\"landingImage\" data-old-hires=\"https://m.media-amazon.com/images/I/8102S5c3wnL._AC_SL1500_.jpg\">"))
                .isEqualTo("https://m.media-amazon.com/images/I/8102S5c3wnL._AC_SL1500_.jpg");
        assertThat(AmazonConnector.extractProductImageFromHtml(
                "<form action=\"/errors/validateCaptcha\">Robot Check</form><meta property=\"og:image\" content=\"https://m.media-amazon.com/images/I/x.jpg\">"))
                .isNull();
        assertThat(AmazonConnector.extractProductImageFromHtml(
                "<meta property=\"og:image\" content=\"https://evil.example.com/x.jpg\">"))
                .isNull();
    }

    @Test
    void deveExtrairCuponsReaisDaKabumEVtexESnapshotHttpDaAmazonSemChrome() {
        IntegrationProperties.LomadeeStore kabumCfg = properties.getRetailers().getKabum();
        kabumCfg.setEnabled(true);
        kabumCfg.setSandboxMode(false);
        properties.getLomadee().setApiKey("");
        properties.getLomadee().setSourceId("");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String kabumWithCoupons = """
                {
                  "data": [
                    {
                      "id": "1051918",
                      "attributes": {
                        "title": "Fonte MSI MAG BN65A 650W",
                        "menu": "Hardware/Fontes",
                        "price": 349.90,
                        "old_price": 377.77,
                        "price_with_discount": 314.90,
                        "available": true,
                        "is_marketplace": false,
                        "product_link": "fonte-msi-650w",
                        "photos": { "g": ["https://images.kabum.com.br/produtos/fotos/1051918/f.jpg"] },
                        "stamps": {
                          "id": 1913,
                          "title": "CUPOM ESQUENTA",
                          "description": "Use o cupom ESQUENTA e ganhe 5% OFF neste item."
                        }
                      }
                    },
                    {
                      "id": "1072445",
                      "attributes": {
                        "title": "Smartphone Pro 512GB",
                        "menu": "Celulares",
                        "price": 12777.77,
                        "old_price": 14998.89,
                        "available": true,
                        "is_marketplace": false,
                        "product_link": "smartphone-pro-512",
                        "photos": { "g": ["https://images.kabum.com.br/produtos/fotos/1072445/p.jpg"] },
                        "offer": {
                          "price": 12777.77,
                          "price_with_discount": 12200.00,
                          "ends_at": 4000000000
                        },
                        "stamps": [
                          {
                            "id": 2693,
                            "title": "CUPOM MORDIDA600",
                            "description": "Use o cupom MORDIDA600 e ganhe R$ 600 OFF neste item."
                          }
                        ]
                      }
                    }
                  ]
                }
                """;

        server.expect(requestTo(startsWith("https://servicespub.prod.api.aws.grupokabum.com.br/catalog/v2/products")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(kabumWithCoupons, MediaType.APPLICATION_JSON));

        KabumHybridConnector kabumConnector = new KabumHybridConnector(
                kabumCfg, properties, resilience, normalizer, deduplicator, fixedClock, builder.build(), objectMapper);
        List<UnifiedOffer> kabumOffers = kabumConnector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.KABUM), true, 1, 10));
        server.verify();

        assertThat(kabumOffers).hasSize(2);
        assertThat(kabumOffers).anySatisfy(o -> {
            assertThat(o.externalId()).isEqualTo("1051918");
            assertThat(o.coupon()).isNotNull();
            assertThat(o.coupon().code()).isEqualTo("ESQUENTA");
            assertThat(o.coupon().discountType()).isEqualTo("PERCENTAGE");
            assertThat(o.coupon().discountValue()).isEqualByComparingTo("5");
        });
        assertThat(kabumOffers).anySatisfy(o -> {
            assertThat(o.externalId()).isEqualTo("1072445");
            assertThat(o.coupon()).isNotNull();
            assertThat(o.coupon().code()).isEqualTo("MORDIDA600");
            assertThat(o.coupon().discountType()).isEqualTo("FIXED");
            assertThat(o.coupon().discountValue()).isEqualByComparingTo("600");
        });

        RestClient.Builder vtexBuilder = RestClient.builder();
        MockRestServiceServer vtexServer = MockRestServiceServer.bindTo(vtexBuilder).build();
        String vtexJson = """
                [
                  {
                    "productId": "1418",
                    "productName": "Notebook Gamer Predator Helios Neo",
                    "link": "https://br-store.acer.com/notebook-predator/p",
                    "clusterHighlights": { "1": "Selo - Cupom PREBLACK" },
                    "items": [
                      {
                        "itemId": "1",
                        "images": [{ "imageUrl": "https://acerstore.vteximg.com.br/arquivos/ids/1/n.jpg" }],
                        "sellers": [{ "sellerDefault": true, "commertialOffer": { "Price": 6999.00, "ListPrice": 8999.00, "AvailableQuantity": 5, "IsAvailable": true } }]
                      }
                    ]
                  },
                  {
                    "productId": "519",
                    "productName": "Liquidificador Oster",
                    "link": "https://www.oster.com.br/liq/p",
                    "clusterHighlights": { "1": "OST - Cupom da Semana", "2": "Cupom Copa 10%" },
                    "items": [
                      {
                        "itemId": "2",
                        "images": [{ "imageUrl": "https://jcsbrasil.vteximg.com.br/arquivos/ids/1/l.jpg" }],
                        "sellers": [{ "sellerDefault": true, "commertialOffer": { "Price": 199.90, "ListPrice": 299.90, "AvailableQuantity": 10, "IsAvailable": true } }]
                      }
                    ]
                  }
                ]
                """;
        vtexServer.expect(requestTo(startsWith("https://br-store.acer.com/api/catalog_system/pub/products/search")))
                .andRespond(withSuccess(vtexJson, MediaType.APPLICATION_JSON));
        VtexPublicRetailerConnector acerConnector = new VtexPublicRetailerConnector(
                RetailerId.ACER, properties.getRetailers().getAcer(), properties,
                resilience, normalizer, deduplicator, fixedClock, vtexBuilder.build(), objectMapper);
        List<UnifiedOffer> acerOffers = acerConnector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.ACER), true, 1, 10));
        vtexServer.verify();
        assertThat(acerOffers).hasSize(2);
        UnifiedOffer withCode = acerOffers.stream().filter(o -> "1418".equals(o.externalId())).findFirst().orElseThrow();
        UnifiedOffer withoutCode = acerOffers.stream().filter(o -> "519".equals(o.externalId())).findFirst().orElseThrow();
        assertThat(withCode.coupon()).isNotNull();
        assertThat(withCode.coupon().code()).isEqualTo("PREBLACK");
        assertThat(withoutCode.coupon()).isNull();

        String amzHtml = """
                <html><head><meta property="og:image" content="https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg"></head>
                <body>
                  <span class="a-price priceToPay"><span class="a-price-whole">449<span class="a-price-decimal">,</span></span><span class="a-price-fraction">90</span></span>
                  <span class="basisPrice"><span class="a-offscreen">R$&nbsp;649,00</span></span>
                </body></html>
                """;
        var snap = AmazonConnector.extractLiveSnapshotFromHtml(amzHtml, fixedClock.instant());
        assertThat(snap).isPresent();
        assertThat(snap.get().currentPrice()).isEqualByComparingTo("449.90");
        assertThat(snap.get().originalPrice()).isEqualByComparingTo("649.00");
        assertThat(snap.get().imageUrl()).isEqualTo("https://m.media-amazon.com/images/I/61aCuWauwBL._AC_SL1000_.jpg");
        assertThat(AmazonConnector.extractLiveSnapshotFromHtml("<html>validateCaptcha</html>")).isEmpty();
    }

    @Test
    void amazonDeveExtrairCuponsDaCreatorsApiEHtmlSemInventarCupomQuandoAusente() {
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setCredentialId("amz-cred-id");
        cfg.setCredentialSecret("amz-cred-secret");
        cfg.setPartnerTag("achoupromo0f-20");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.amazon.com/auth/o2/token"))
                .andRespond(withSuccess("{\"access_token\":\"amz-tok\",\"expires_in\":3600}", MediaType.APPLICATION_JSON));
        String creatorsWithAndWithoutCoupon = """
                {
                  "SearchResult": {
                    "Items": [
                      {
                        "ASIN": "B0COUPON01",
                        "DetailPageURL": "https://www.amazon.com.br/dp/B0COUPON01",
                        "ItemInfo": {
                          "Title": { "DisplayValue": "Monitor Gamer 27 LG UltraGear" },
                          "Classifications": { "ProductGroup": { "DisplayValue": "Personal Computer" } }
                        },
                        "Images": { "Primary": { "Large": { "URL": "https://m.media-amazon.com/images/I/lg.jpg" } } },
                        "Offers": {
                          "Listings": [
                            {
                              "Price": { "Amount": 1299.00, "Currency": "BRL" },
                              "SavingBasis": { "Amount": 1799.00 },
                              "Availability": { "Message": "Em estoque" },
                              "DeliveryInfo": { "IsFreeShippingEligible": true },
                              "Promotions": [
                                { "Type": "Coupon", "PromoCode": "LGTECH10", "DisplayName": "Cupom LGTECH10 10% OFF", "DiscountPercent": 10 }
                              ]
                            }
                          ]
                        }
                      },
                      {
                        "ASIN": "B0NOCOUPO2",
                        "DetailPageURL": "https://www.amazon.com.br/dp/B0NOCOUPO2?tag=tagerrada-20",
                        "ItemInfo": { "Title": { "DisplayValue": "Echo Dot 5a Geracao" } },
                        "Images": { "Primary": { "Large": { "URL": "https://m.media-amazon.com/images/I/echo.jpg" } } },
                        "Offers": {
                          "Listings": [
                            {
                              "Price": { "Amount": 349.00, "Currency": "BRL" },
                              "SavingBasis": { "Amount": 449.00 },
                              "Availability": { "Message": "Em estoque" }
                            }
                          ]
                        }
                      }
                    ]
                  }
                }
                """;
        server.expect(requestTo("https://affiliate-program.amazon.com/creatorsapi/v1/searchItems"))
                .andRespond(withSuccess(creatorsWithAndWithoutCoupon, MediaType.APPLICATION_JSON));

        AmazonConnector connector = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);
        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("monitor", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 10));
        server.verify();

        assertThat(offers).hasSize(2);
        UnifiedOffer withCoupon = offers.get(0);
        assertThat(withCoupon.coupon()).isNotNull();
        assertThat(withCoupon.coupon().code()).isEqualTo("LGTECH10");
        assertThat(withCoupon.coupon().discountType()).isEqualTo("PERCENTAGE");
        assertThat(withCoupon.coupon().discountValue()).isEqualByComparingTo("10");
        assertThat(withCoupon.urlAffiliate()).contains("tag=achoupromo0f-20");

        UnifiedOffer withoutCoupon = offers.get(1);
        assertThat(withoutCoupon.coupon()).isNull();
        assertThat(withoutCoupon.urlAffiliate()).contains("tag=achoupromo0f-20").doesNotContain("tagerrada-20");

        // HTML com codigo promocional explicito
        String htmlWithCode = "<div id=\"promoMessageCXCW\">Use o cupom AMZ50OFF para ganhar R$ 50,00 de desconto</div>";
        var snapCode = AmazonConnector.extractLiveSnapshotFromHtml(htmlWithCode, fixedClock.instant());
        assertThat(snapCode).isPresent();
        assertThat(snapCode.get().coupon()).isNotNull();
        assertThat(snapCode.get().coupon().code()).isEqualTo("AMZ50OFF");
        assertThat(snapCode.get().coupon().discountType()).isEqualTo("FIXED");
        assertThat(snapCode.get().coupon().discountValue()).isEqualByComparingTo("50.00");

        // HTML com cupom clicavel sem codigo -> nao inventa code (fica null)
        String htmlClickable = "<div id=\"vpcButton\">Aplicar cupom de 15% na finalizacao</div>";
        var snapClick = AmazonConnector.extractLiveSnapshotFromHtml(htmlClickable, fixedClock.instant());
        assertThat(snapClick).isPresent();
        assertThat(snapClick.get().coupon()).isNotNull();
        assertThat(snapClick.get().coupon().code()).isNull();
        assertThat(snapClick.get().coupon().discountType()).isEqualTo("PERCENTAGE");

        // HTML sem cupom -> coupon == null
        assertThat(AmazonConnector.extractCouponFromHtml("<html><div>Oferta normal</div></html>", fixedClock.instant())).isNull();
        // HTML com CAPTCHA -> aborta e retorna null
        assertThat(AmazonConnector.extractCouponFromHtml("<html>validateCaptcha Use o cupom FAKE10</html>", fixedClock.instant())).isNull();
    }

    @Test
    void amazonSiteStripeCatalogoExpandidoEBuscaPublicaComGuardAntiBot() {
        IntegrationProperties.Amazon cfg = properties.getRetailers().getAmazon();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setCredentialId("");
        cfg.setCredentialSecret("");
        cfg.setPartnerTag("achoupromo0f-20");

        java.util.List<Integer> requestedPages = new java.util.ArrayList<>();
        AmazonConnector connector = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper) {
            @Override
            protected List<UnifiedOffer> searchPublicSiteStripe(String query, int maxItems, int page) {
                requestedPages.add(page);
                return List.of();
            }

            @Override
            protected Optional<LiveAmazonSnapshot> fetchLiveSnapshot(String canonicalUrl, Instant fetchedAt) {
                return Optional.empty();
            }
        };

        List<UnifiedOffer> allCatalog = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 50));
        assertThat(allCatalog.size()).isGreaterThanOrEqualTo(45);
        assertThat(allCatalog).allSatisfy(offer -> {
            assertThat(offer.urlAffiliate()).startsWith("https://www.amazon.com.br/dp/")
                    .contains("tag=achoupromo0f-20");
            assertThat(offer.imageUrl()).startsWith("https://");
        });

        List<UnifiedOffer> airFryers = connector.search(
                new SearchCriteria("airfyers", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 50));
        assertThat(airFryers.size()).isGreaterThanOrEqualTo(4);

        List<UnifiedOffer> mouses = connector.search(
                new SearchCriteria("mouse", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 50));
        assertThat(mouses.size()).isGreaterThanOrEqualTo(4);

        List<UnifiedOffer> mousepads = connector.search(
                new SearchCriteria("mousepad", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 50));
        assertThat(mousepads.size()).isGreaterThanOrEqualTo(3);

        List<UnifiedOffer> mousepadsPage2 = connector.search(
                new SearchCriteria("mousepad", null, null, null, Set.of(RetailerId.AMAZON), true, 2, 50));
        assertThat(mousepadsPage2.size()).isGreaterThanOrEqualTo(3);
        assertThat(requestedPages).contains(1, 2);

        AmazonConnector liveOverrideConnector = new AmazonConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper) {
            @Override
            protected List<UnifiedOffer> searchPublicSiteStripe(String query, int maxItems, int page) {
                return List.of();
            }

            @Override
            protected Optional<LiveAmazonSnapshot> fetchLiveSnapshot(String canonicalUrl, Instant fetchedAt) {
                return Optional.of(new LiveAmazonSnapshot(
                        new BigDecimal("399.00"),
                        new BigDecimal("399.00"),
                        "https://m.media-amazon.com/images/I/live.jpg",
                        fetchedAt
                ));
            }
        };
        UnifiedOffer expiredPromo = liveOverrideConnector.search(
                new SearchCriteria("Echo Dot", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 5))
                .get(0);
        assertThat(expiredPromo.pricing().currentPrice()).isEqualByComparingTo("399.00");
        assertThat(expiredPromo.pricing().discountPercentage()).isEqualByComparingTo("0.00");

        List<UnifiedOffer> tvs = connector.search(
                new SearchCriteria("tv", null, null, null, Set.of(RetailerId.AMAZON), true, 1, 50));
        assertThat(tvs.size()).isGreaterThanOrEqualTo(4);

        String searchHtml = """
                <html><body>
                  <div data-asin="B0VALID123"><div data-component-type="s-search-result">
                    <img class="s-image" src="https://m.media-amazon.com/images/I/51demo._AC_UL320_.jpg" alt="Air Fryer Digital Mondial 5L Preto">
                    <h2><span>Air Fryer Digital Mondial 5L Preto</span></h2>
                    <span class="a-price"><span class="a-price-whole">299<span class="a-price-decimal">,</span></span><span class="a-price-fraction">90</span></span>
                    <span class="a-price a-text-price" data-a-strike="true"><span class="a-offscreen">R$&nbsp;499,90</span></span>
                    <span>4,8 de 5 estrelas</span><a aria-label="1.250 classificações"></a>
                    <div>Entrega GRÁTIS</div>
                    <div>Use o cupom AIR20 para ganhar 10%</div>
                  </div></div>
                  <div data-asin="B0PARCELA9"><div data-component-type="s-search-result">
                    <img class="s-image" src="https://m.media-amazon.com/images/I/51parcela._AC_UL320_.jpg" alt="Mouse Gamer XYZ">
                    <h2><span>Mouse Gamer XYZ</span></h2>
                    <span class="a-price"><span class="a-price-whole">240<span class="a-price-decimal">,</span></span><span class="a-price-fraction">00</span></span>
                    <span class="a-price a-text-price"><span class="a-offscreen">R$ 40,00</span></span>
                    <span>4,8 de 5 estrelas</span><a aria-label="500 classificações"></a>
                  </div></div>
                </body></html>
                """;
        List<UnifiedOffer> parsed = connector.parsePublicSearchResults(searchHtml, fixedClock.instant());
        assertThat(parsed).hasSize(1);
        UnifiedOffer liveItem = parsed.get(0);
        assertThat(liveItem.externalId()).isEqualTo("B0VALID123");
        assertThat(liveItem.urlAffiliate()).isEqualTo("https://www.amazon.com.br/dp/B0VALID123?tag=achoupromo0f-20&linkCode=ll1&language=pt_BR");
        assertThat(liveItem.imageUrl()).isEqualTo("https://m.media-amazon.com/images/I/51demo._AC_UL640_QL65_.jpg");
        assertThat(liveItem.pricing().currentPrice()).isEqualByComparingTo("299.90");
        assertThat(liveItem.pricing().originalPrice()).isEqualByComparingTo("499.90");
        assertThat(liveItem.coupon()).isNotNull();
        assertThat(liveItem.coupon().code()).isEqualTo("AIR20");
        assertThat(liveItem.shipping().freeShipping()).isTrue();
        assertThat(connector.parsePublicSearchResults("<html>validateCaptcha</html>", fixedClock.instant())).isEmpty();
    }

    @Test
    void shopeeCuradoSemOpenApiDeveCarregarOfertasReaisRespeitandoExpiracaoENaoInventandoCampos() {
        IntegrationProperties.Shopee cfg = properties.getRetailers().getShopee();
        cfg.setEnabled(true);
        cfg.setSandboxMode(false);
        cfg.setCuratedCatalogEnabled(true);
        cfg.setAppId("");
        cfg.setAppSecret("");
        cfg.setAffiliateId("18334641346");

        Clock activeClock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);
        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, activeClock, RestClient.builder(), objectMapper);

        assertThat(connector.hasRealCredentials()).isTrue();
        assertThat(connector.hasOpenApiCredentials()).isFalse();
        assertThat(connector.checkHealth().operationalStatus()).isEqualTo("UP_REAL");

        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 50));
        assertThat(offers).hasSize(14);
        assertThat(offers).allSatisfy(offer -> {
            assertThat(offer.retailer()).isEqualTo(RetailerId.SHOPEE);
            assertThat(offer.connectorSource()).isEqualTo("SHOPEE_CURATED");
            assertThat(offer.dataSourceMode()).isEqualTo(DataSourceMode.REAL);
            assertThat(offer.urlAffiliate()).startsWith("https://s.shopee.com.br/");
            assertThat(ShopeeConnector.isValidShopeeAffiliateUrl(offer.urlAffiliate(), "18334641346")).isTrue();
            assertThat(offer.shipping()).isNull();
            assertThat(offer.stock()).isNotNull();
            assertThat(offer.stock().inStock()).isTrue();
            assertThat(offer.stock().availableQuantity()).isNull();
            assertThat(offer.pricing()).isNotNull();
            assertThat(offer.pricing().discountPercentage()).isGreaterThanOrEqualTo(new BigDecimal("15.00"));
            assertThat(offer.rating()).isNotNull();
            assertThat(offer.rating().averageStars()).isGreaterThanOrEqualTo(new BigDecimal("4.2"));
            assertThat(offer.timestamps().collectedAt()).isEqualTo(activeClock.instant());
            assertThat(offer.timestamps().expiresAt()).isEqualTo(activeClock.instant().plusSeconds(86400));
        });

        List<UnifiedOffer> creatinaOnly = connector.search(
                new SearchCriteria("Creatina", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 10));
        assertThat(creatinaOnly).hasSize(1);
        assertThat(creatinaOnly.get(0).externalId()).isEqualTo("18699254225");
        assertThat(creatinaOnly.get(0).seller().isOfficialStore()).isTrue();
        assertThat(connector.getOffer("18699254225")).isPresent();

        // Catálogo contínuo (sem expiresAt fixo) renova collectedAt e expiresAt a cada coleta igual Amazon SiteStripe
        Clock futureClock = Clock.fixed(Instant.parse("2026-12-20T12:00:00Z"), ZoneOffset.UTC);
        ShopeeConnector renewedConnector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, futureClock, RestClient.builder(), objectMapper);
        List<UnifiedOffer> renewed = renewedConnector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 50));
        assertThat(renewed).hasSize(14);
        assertThat(renewed).allSatisfy(offer -> {
            assertThat(offer.timestamps().collectedAt()).isEqualTo(futureClock.instant());
            assertThat(offer.timestamps().expiresAt()).isEqualTo(futureClock.instant().plusSeconds(86400));
        });

        // Ofertas com expiresAt explícito vencido continuam sendo bloqueadas em search e getOffer
        Clock datedClock = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC);
        ShopeeConnector datedConnector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, datedClock, RestClient.builder(), objectMapper) {
            @Override
            protected List<ShopeeAffiliateOfferRequest> loadCuratedCatalog() {
                Instant past = datedClock.instant().minusSeconds(60);
                Instant future = datedClock.instant().plusSeconds(3600);
                return List.of(
                        new ShopeeAffiliateOfferRequest(
                                "https://shopee.com.br/product/1/11111", "https://s.shopee.com.br/expirado1",
                                "11111", "Oferta Expirada", new BigDecimal("50.00"), new BigDecimal("100.00"),
                                null, "outros", true, null, null, null, null, null, null, null,
                                new BigDecimal("4.8"), null, 100, datedClock.instant().minusSeconds(7200), past,
                                null, null, null, null, null, false),
                        new ShopeeAffiliateOfferRequest(
                                "https://shopee.com.br/product/1/22222", null,
                                "22222", "Oferta Vigente", new BigDecimal("60.00"), new BigDecimal("100.00"),
                                null, "outros", true, null, null, null, null, null, null, null,
                                new BigDecimal("4.8"), null, 100, datedClock.instant().minusSeconds(300), future,
                                null, null, null, null, null, false)
                );
            }
        };
        List<UnifiedOffer> activeDated = datedConnector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 10));
        assertThat(activeDated).hasSize(1);
        assertThat(activeDated.get(0).externalId()).isEqualTo("22222");
        assertThat(datedConnector.getOffer("11111")).isEmpty();
        assertThat(datedConnector.getOffer("22222")).isPresent();
    }

    @Test
    void shopeeConnectorNaoDeveInventarFreteEstoqueExpiracaoNemFallbackUtmESuportarShopTypeArray() throws Exception {
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setAppId("");
        properties.getRetailers().getShopee().setAppSecret("");

        ShopeeConnector noApiConnector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper);

        // Nunca simula link afiliado acrescentando ?utm_source=... à URL comum
        assertThatThrownBy(() -> noApiConnector.buildAffiliateUrl(
                "https://shopee.com.br/product/1242044379/18699254225", "achovitrine"))
                .isInstanceOf(RegraDeNegocioException.class);
        assertThat(noApiConnector.buildAffiliateUrl("https://s.shopee.com.br/3VmSFnOUcg", "achovitrine"))
                .isEqualTo("https://s.shopee.com.br/3VmSFnOUcg");

        // Normalização Open API sem frete/estoque/expiração não fabrica campos e entende shopType [1]
        var rawNode = objectMapper.readTree("""
                {
                  "itemId": "778899",
                  "productName": "Produto Teste Oficial",
                  "priceMin": "120.00",
                  "productLink": "https://shopee.com.br/product/10/778899",
                  "offerLink": "https://s.shopee.com.br/testeOk",
                  "shopId": "10",
                  "shopName": "Marca Store",
                  "shopType": [1],
                  "ratingStar": "4.9"
                }
                """);
        UnifiedOffer normalized = noApiConnector.normalize(rawNode, DataSourceMode.REAL);
        assertThat(normalized.seller().isOfficialStore()).isTrue();
        assertThat(normalized.shipping()).isNull();
        assertThat(normalized.stock()).isNull();
        assertThat(normalized.timestamps().expiresAt()).isNull();
        assertThat(normalized.pricing().originalPrice()).isNull();
        assertThat(normalized.pricing().discountPercentage()).isNull();

        // Rejeições em buildCuratedOffer: link HTTP, URL comum como affiliateUrl, SSRF, expirada e imagem fora do CDN
        Instant future = fixedClock.instant().plusSeconds(3600);
        assertThatThrownBy(() -> noApiConnector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/product/1/2", "http://s.shopee.com.br/3VmSFnOUcg", "2", "Item",
                new BigDecimal("50.00"), null, null, null, true, null, null, null, null,
                null, null, null, null, null, null, fixedClock.instant(), future, null, null, null, null, null, false)))
                .isInstanceOf(RegraDeNegocioException.class);
        assertThatThrownBy(() -> noApiConnector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/product/1/2", "https://shopee.com.br/product/1/2", "2", "Item",
                new BigDecimal("50.00"), null, null, null, true, null, null, null, null,
                null, null, null, null, null, null, fixedClock.instant(), future, null, null, null, null, null, false)))
                .isInstanceOf(RegraDeNegocioException.class);
        assertThatThrownBy(() -> noApiConnector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/product/1/2", "https://127.0.0.1/abc", "2", "Item",
                new BigDecimal("50.00"), null, null, null, true, null, null, null, null,
                null, null, null, null, null, null, fixedClock.instant(), future, null, null, null, null, null, false)))
                .isInstanceOf(RegraDeNegocioException.class);
        assertThatThrownBy(() -> noApiConnector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/product/1/2", "https://s.shopee.com.br/3VmSFnOUcg", "2", "Item",
                new BigDecimal("50.00"), null, null, null, true, null, null, null, null,
                null, null, null, null, null, null, fixedClock.instant(), fixedClock.instant().minusSeconds(60),
                null, null, null, null, null, false)))
                .isInstanceOf(RegraDeNegocioException.class);
        assertThatThrownBy(() -> noApiConnector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/product/1/2", "https://s.shopee.com.br/3VmSFnOUcg", "2", "Item",
                new BigDecimal("50.00"), null, "https://evil.example.com/img.jpg", null, true, null, null, null, null,
                null, null, null, null, null, null, fixedClock.instant(), future, null, null, null, null, null, false)))
                .isInstanceOf(RegraDeNegocioException.class);
    }

    @Test
    void shopeeOpenApiDeveManterShortLinkEstavelEmCacheParaDeduplicacao() {
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setAppId("150099");
        properties.getRetailers().getShopee().setAppSecret("segredo-teste-shopee");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://open-api.affiliate.shopee.com.br/graphql"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("generateShortLink")))
                .andRespond(withSuccess("{\"data\":{\"generateShortLink\":{\"shortLink\":\"https://s.shopee.com.br/estavel123\"}}}",
                        MediaType.APPLICATION_JSON));

        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);

        String first = connector.buildAffiliateUrl("https://shopee.com.br/product/10/20", "achovitrine");
        String second = connector.buildAffiliateUrl("https://shopee.com.br/product/10/20", "achovitrine");
        server.verify();
        assertThat(first).isEqualTo("https://s.shopee.com.br/estavel123");
        assertThat(second).isEqualTo(first);
    }

    @Test
    void shopeeSiteStripeUniversalLinkDeveGerarAnRedirEstavelBuscarCuponsPromocoesEValidarSeguranca() {
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setCuratedCatalogEnabled(true);
        properties.getRetailers().getShopee().setAppId("");
        properties.getRetailers().getShopee().setAppSecret("");
        properties.getRetailers().getShopee().setAffiliateId("18334641346");
        properties.getRetailers().getShopee().setSubId("acho_vitrine");

        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper);

        assertThat(connector.hasAffiliateId()).isTrue();
        assertThat(connector.getEffectiveAffiliateId()).isEqualTo("18334641346");
        assertThat(connector.getEffectiveSubId()).isEqualTo("achovitrine");

        // Canonicalização garante URL determinística para deduplicação sha256(urlAffiliate)
        String fromSlug = connector.buildAffiliateUrl(
                "https://shopee.com.br/Creatina-Monohidratada-i.1242044379.18699254225?sp_atk=abc&xptdk=xyz", null);
        String fromCanonical = connector.buildAffiliateUrl(
                "https://shopee.com.br/product/1242044379/18699254225", null);
        assertThat(fromSlug).isEqualTo(fromCanonical);
        assertThat(fromSlug).startsWith("https://s.shopee.com.br/an_redir?origin_link=");
        assertThat(fromSlug).contains("affiliate_id=18334641346");
        assertThat(fromSlug).contains("sub_id=achovitrine");
        assertThat(ShopeeConnector.isValidShopeeAffiliateUrl(fromSlug, "18334641346")).isTrue();
        assertThat(ShopeeConnector.isValidShopeeAffiliateUrl(fromSlug, "99999999999")).isFalse();

        // Atalhos SiteStripe: busca, relâmpago, cupons e loja oficial
        assertThat(connector.buildSiteStripeSearchUrl("air fryer")).contains("air%2Bfryer").contains("affiliate_id=18334641346");
        assertThat(connector.buildSiteStripeFlashSaleUrl()).contains("flash_sale").contains("affiliate_id=18334641346");
        assertThat(connector.buildSiteStripeCouponsUrl()).contains("cupons-diarios").contains("affiliate_id=18334641346");
        assertThat(connector.buildSiteStripeOfficialStoreUrl()).contains("shopee-oficial").contains("affiliate_id=18334641346");

        // Bloqueia an_redir com origin_link SSRF/HTTP/externo
        assertThat(ShopeeConnector.isValidShopeeAffiliateUrl(
                "https://s.shopee.com.br/an_redir?origin_link=http%3A%2F%2F169.254.169.254%2Flatest&affiliate_id=18334641346")).isFalse();
        assertThat(ShopeeConnector.isValidShopeeAffiliateUrl(
                "https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fevil.example.com%2Fp&affiliate_id=18334641346")).isFalse();
        assertThat(ShopeeConnector.isValidShopeeAffiliateUrl(
                "https://s.shopee.com.br/an_redir?origin_link=https%3A%2F%2Fshopee.com.br%2Fproduct%2F1%2F2")).isFalse();

        // Cadastro manual sem affiliateUrl gera an_redir automaticamente quando affiliateId está configurado
        Instant future = fixedClock.instant().plusSeconds(7200);
        UnifiedOffer manualAuto = connector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/Creatina-i.1242044379.18699254225?sp_atk=noise",
                null,
                null,
                "Creatina Dark Lab 300g",
                new BigDecimal("39.90"),
                new BigDecimal("74.90"),
                "https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3",
                "esporte-e-lazer",
                true,
                null,
                null,
                null,
                null,
                "1242044379",
                "Dark Lab Oficial",
                true,
                new BigDecimal("4.9"),
                1000,
                null,
                fixedClock.instant(),
                future,
                "DARK10",
                "10% OFF",
                new BigDecimal("10"),
                "PERCENTAGE",
                future,
                false
        ));
        assertThat(manualAuto.externalId()).isEqualTo("18699254225");
        assertThat(manualAuto.urlAffiliate()).isEqualTo(fromCanonical);

        // Busca curada entende "oficial" e "promocao"
        Clock activeClock = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);
        ShopeeConnector activeConnector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, activeClock, RestClient.builder(), objectMapper);
        List<UnifiedOffer> officialOnly = activeConnector.search(
                new SearchCriteria("oficial", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 10));
        assertThat(officialOnly).isNotEmpty();
        assertThat(officialOnly).allSatisfy(o -> assertThat(o.seller().isOfficialStore()).isTrue());
    }

    @Test
    void shopeeOpenApiDeveUsarListTypeESortTypeNaBuscaPorPromocoesENormais() {
        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setAppId("150099");
        properties.getRetailers().getShopee().setAppSecret("segredo-teste-shopee");
        properties.getRetailers().getShopee().setAffiliateId("18334641346");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String searchResp = """
                {
                  "data": {
                    "productOfferV2": {
                      "nodes": [
                        {
                          "itemId": "33445566",
                          "productName": "Air Fryer Philips Walita",
                          "priceMin": "299.90",
                          "priceDiscountRate": "25",
                          "imageUrl": "https://down-br.img.susercontent.com/file/airfryer.jpg",
                          "productLink": "https://shopee.com.br/product/55/33445566",
                          "offerLink": "https://s.shopee.com.br/openApiOk",
                          "shopId": "55",
                          "shopName": "Philips Oficial",
                          "shopType": [1],
                          "ratingStar": "4.9",
                          "soldCount": 420
                        }
                      ]
                    }
                  }
                }
                """;
        server.expect(requestTo("https://open-api.affiliate.shopee.com.br/graphql"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"listType\":2")))
                .andExpect(content().string(containsString("\"sortType\":2")))
                .andRespond(withSuccess(searchResp, MediaType.APPLICATION_JSON));

        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, builder, objectMapper);
        List<UnifiedOffer> offers = connector.search(
                new SearchCriteria("", null, null, null, Set.of(RetailerId.SHOPEE), true, 1, 10));

        server.verify();
        assertThat(offers).hasSize(1);
        assertThat(offers.get(0).rating().soldCount()).isEqualTo(420);
        assertThat(offers.get(0).seller().isOfficialStore()).isTrue();
    }

    @Test
    void shopeeConnectorDeveNormalizarImagensEReconhecerCampanha1212EReputacaoPreferido() {
        assertThat(ShopeeConnector.normalizeShopeeImageUrl("br-11134207-820l8-ms0du9lcw8p1d3"))
                .isEqualTo("https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3");
        assertThat(ShopeeConnector.normalizeShopeeImageUrl("/file/br-11134207-820l8-ms0du9lcw8p1d3_tn"))
                .isEqualTo("https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3");
        assertThat(ShopeeConnector.normalizeShopeeImageUrl("//down-br.img.susercontent.com/file/sg-11134201-7rffm-m4f5wo6pi7mjaa"))
                .isEqualTo("https://down-br.img.susercontent.com/file/sg-11134201-7rffm-m4f5wo6pi7mjaa");
        assertThat(ShopeeConnector.normalizeShopeeImageUrl("http://cf.shopee.com.br/file/br-11134207-7r98o-lv5t7hdbdzmle6_tn"))
                .isEqualTo("https://down-br.img.susercontent.com/file/br-11134207-7r98o-lv5t7hdbdzmle6");
        assertThat(ShopeeConnector.normalizeShopeeImageUrl("https://169.254.169.254/latest")).isNull();
        assertThat(ShopeeConnector.normalizeShopeeImageUrl("https://evil.example.com/a.jpg")).isNull();

        properties.getRetailers().getShopee().setEnabled(true);
        properties.getRetailers().getShopee().setSandboxMode(false);
        properties.getRetailers().getShopee().setAffiliateId("18334641346");
        ShopeeConnector connector = new ShopeeConnector(
                properties, resilience, normalizer, deduplicator, fixedClock, RestClient.builder(), objectMapper);

        Instant future = fixedClock.instant().plusSeconds(3600);
        UnifiedOffer promo1212 = connector.buildCuratedOffer(new ShopeeAffiliateOfferRequest(
                "https://shopee.com.br/product/1242044379/99887766",
                null,
                "99887766",
                "Oferta 12.12 Shopee",
                new BigDecimal("49.90"),
                new BigDecimal("99.90"),
                "http://cf.shopee.com.br/file/br-11134207-820l8-ms0du9lcw8p1d3_tn",
                "tecnologia",
                true,
                5,
                true,
                BigDecimal.ZERO,
                "SHOPEE_XPRESS",
                "1242044379",
                "Loja Preferida",
                false,
                new BigDecimal("4.9"),
                250,
                500,
                fixedClock.instant(),
                future,
                "SHOPEE1212",
                "Cupom 12.12",
                new BigDecimal("10.00"),
                "FIXED",
                future,
                false,
                "12.12",
                "PREFERRED"
        ));

        assertThat(promo1212.connectorSource()).isEqualTo("SHOPEE_CURATED_12_12");
        assertThat(promo1212.imageUrl())
                .isEqualTo("https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3");
        assertThat(promo1212.seller().reputationLevel()).isEqualTo("PREFERRED");
    }
}

