package com.ecommerce.filtros;

import com.ecommerce.filtros.config.FilterProperties;
import com.ecommerce.filtros.dto.UnifiedOfferDto;
import com.ecommerce.filtros.model.DataSourceMode;
import com.ecommerce.filtros.model.LojaParceira;
import com.ecommerce.filtros.model.RetailerId;
import com.ecommerce.filtros.service.OfferQualityFilterEngine;
import com.ecommerce.filtros.service.PriceStatisticsCalculator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OfferQualityFilterEngineTest {

    private FilterProperties properties;
    private PriceStatisticsCalculator calculator;
    private OfferQualityFilterEngine engine;
    private Instant now;
    private LojaParceira store;

    @BeforeEach
    void setUp() {
        properties = new FilterProperties();
        properties.getRules().setBlockSandboxOffers(true);
        calculator = new PriceStatisticsCalculator();
        engine = new OfferQualityFilterEngine(properties, calculator);
        now = Instant.parse("2026-11-25T15:00:00Z");

        store = new LojaParceira();
        store.setIdLoja("SHOPEE");
        store.setAtiva(true);
        store.setConfiancaBase(new BigDecimal("82.00"));
    }

    @Test
    void deveAprovarOfertaRealComDescontoVerificadoECalcularQualityScore() {
        UnifiedOfferDto offer = buildOffer(
                RetailerId.SHOPEE,
                DataSourceMode.REAL,
                new BigDecimal("3499.00"),
                new BigDecimal("4699.00"),
                new BigDecimal("25.54"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.9"),
                true,
                15,
                true,
                "https://s.shopee.com.br/ofertaOk"
        );

        OfferQualityFilterEngine.EvaluationOutcome outcome = engine.evaluate(
                offer, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
        );

        assertThat(outcome.approved()).isTrue();
        assertThat(outcome.realDiscountVerified()).isFalse();
        assertThat(outcome.qualityScore()).isGreaterThan(new BigDecimal("60.00"));
        assertThat(outcome.rejectionReasons()).isEmpty();

        // Com mediana historica de 30 dias favoravel, realDiscountVerified passa a true
        PriceStatisticsCalculator.PriceHistoryStats historyStats = new PriceStatisticsCalculator.PriceHistoryStats(
                new BigDecimal("4699.00"),
                new BigDecimal("4599.00"),
                new BigDecimal("3599.00"),
                8,
                12
        );
        OfferQualityFilterEngine.EvaluationOutcome verifiedOutcome = engine.evaluate(
                offer, store, historyStats, now
        );
        assertThat(verifiedOutcome.approved()).isTrue();
        assertThat(verifiedOutcome.realDiscountVerified()).isTrue();
        assertThat(verifiedOutcome.realDiscountPercentage()).isEqualByComparingTo("23.92");
    }

    @Test
    void deveDetectarFalsoDescontoMetadeDoDobroContraMediana30Dias() {
        // Vendedor anuncia "De 399.00 por 195.00" (51% anunciado), mas mediana de 30 dias foi 199.90 (2.45% real)
        UnifiedOfferDto offer = buildOffer(
                RetailerId.MERCADO_LIVRE,
                DataSourceMode.REAL,
                new BigDecimal("195.00"),
                new BigDecimal("399.00"),
                new BigDecimal("51.13"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.8"),
                true,
                20,
                true,
                "https://mercadolivre.com.br/oferta?matt_tool=123"
        );

        PriceStatisticsCalculator.PriceHistoryStats historyStats = new PriceStatisticsCalculator.PriceHistoryStats(
                new BigDecimal("201.00"),
                new BigDecimal("199.90"),
                new BigDecimal("179.90"),
                10,
                15
        );

        OfferQualityFilterEngine.EvaluationOutcome outcome = engine.evaluate(offer, store, historyStats, now);

        assertThat(outcome.approved()).isFalse();
        assertThat(outcome.realDiscountVerified()).isFalse();
        assertThat(outcome.rejectionReasons()).anyMatch(r -> r.startsWith("FAKE_DISCOUNT_DETECTED"));
    }

    @Test
    void deveRejeitarOfertaInternacionalQuandoImpostoRemessaConformeCorroiODesconto() {
        // Preco 240 vs original 399 parece 39.8% OFF, mas com 106.99 de imposto fica 346.99 (apenas 13.04% OFF)
        UnifiedOfferDto corrodedOffer = buildOffer(
                RetailerId.ALIEXPRESS,
                DataSourceMode.REAL,
                new BigDecimal("240.00"),
                new BigDecimal("399.00"),
                new BigDecimal("39.85"),
                true,
                new BigDecimal("106.99"),
                null,
                new BigDecimal("4.8"),
                false,
                null,
                true,
                "https://s.click.aliexpress.com/e/_ssd"
        );

        OfferQualityFilterEngine.EvaluationOutcome corrodedOutcome = engine.evaluate(
                corrodedOffer, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
        );
        assertThat(corrodedOutcome.approved()).isFalse();
        assertThat(corrodedOutcome.effectiveCostBrl()).isEqualByComparingTo("346.99");
        assertThat(corrodedOutcome.rejectionReasons()).anyMatch(r -> r.startsWith("EFFECTIVE_DISCOUNT_BELOW_MINIMUM"));

        // Com cupom de 15 e preco 145 + imposto 64.64 = 194.64 vs 260.00 -> 25.14% OFF -> APROVADO
        UnifiedOfferDto goodOffer = buildOffer(
                RetailerId.ALIEXPRESS,
                DataSourceMode.REAL,
                new BigDecimal("145.00"),
                new BigDecimal("260.00"),
                new BigDecimal("44.23"),
                true,
                new BigDecimal("64.64"),
                new UnifiedOfferDto.Coupon("BRJBL15", "R$ 15 OFF", new BigDecimal("15.00"), "FIXED", null),
                new BigDecimal("4.8"),
                false,
                null,
                true,
                "https://s.click.aliexpress.com/e/_jbl"
        );

        OfferQualityFilterEngine.EvaluationOutcome goodOutcome = engine.evaluate(
                goodOffer, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
        );
        assertThat(goodOutcome.approved()).isTrue();
        assertThat(goodOutcome.effectiveCostBrl()).isEqualByComparingTo("194.64");
        assertThat(goodOutcome.realDiscountVerified()).isFalse();
    }

    @Test
    void deveRejeitarVendedorNaoOficialNoColdStartComPoucasAvaliacoes() {
        UnifiedOfferDto lowReviews = buildOffer(
                RetailerId.SHOPEE,
                DataSourceMode.REAL,
                new BigDecimal("199.00"),
                new BigDecimal("299.00"),
                new BigDecimal("33.44"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.9"),
                false,
                10,
                true,
                "https://s.shopee.com.br/poucas-avaliacoes"
        );
        UnifiedOfferDto withTwoReviews = new UnifiedOfferDto(
                lowReviews.internalId(), lowReviews.retailer(), lowReviews.connectorSource(),
                lowReviews.dataSourceMode(), lowReviews.externalId(), lowReviews.eanGtin(),
                lowReviews.skuCanonical(), lowReviews.title(), lowReviews.urlOriginal(),
                lowReviews.urlAffiliate(), lowReviews.imageUrl(), lowReviews.pricing(),
                lowReviews.coupon(), lowReviews.category(),
                new UnifiedOfferDto.Rating(new BigDecimal("4.9"), 2, 10),
                lowReviews.seller(), lowReviews.shipping(), lowReviews.stock(),
                lowReviews.timestamps(), lowReviews.contentHash()
        );

        OfferQualityFilterEngine.EvaluationOutcome outcome = engine.evaluate(
                withTwoReviews, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
        );
        assertThat(outcome.approved()).isFalse();
        assertThat(outcome.rejectionReasons()).anyMatch(r -> r.startsWith("INSUFFICIENT_REVIEWS_WITHOUT_HISTORY"));
    }

    @Test
    void deveBloquearOfertaSandboxEmModoProducaoERejeitarViolacoesDeEstoqueNotaELink() {
        UnifiedOfferDto badOffer = buildOffer(
                RetailerId.SHOPEE,
                DataSourceMode.SANDBOX,
                new BigDecimal("100.00"),
                new BigDecimal("1200.00"),
                new BigDecimal("91.67"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("3.8"),
                false,
                2,
                true,
                "http://169.254.169.254/latest"
        );

        OfferQualityFilterEngine.EvaluationOutcome outcome = engine.evaluate(
                badOffer, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
        );

        assertThat(outcome.approved()).isFalse();
        assertThat(outcome.rejectionReasons()).contains(
                "SANDBOX_OFFER_NOT_PUBLISHABLE",
                "MISSING_OR_INVALID_AFFILIATE_URL",
                "SUSPECTED_FAKE_DISCOUNT_ABOVE_90PCT"
        );
        assertThat(outcome.rejectionReasons()).anyMatch(r -> r.startsWith("INSUFFICIENT_STOCK"));
        assertThat(outcome.rejectionReasons()).anyMatch(r -> r.startsWith("LOW_PRODUCT_RATING"));
    }

    @Test
    void deveRejeitarUrlsSsrfLocalhostPrivadasCredenciaisEIpv6() {
        List<String> ssrfUrls = List.of(
                "http://localhost:8080/produtos",
                "http://127.0.0.1:8081/api",
                "http://10.0.0.5/admin",
                "http://172.16.0.10/internal",
                "http://192.168.0.1/router",
                "http://100.64.0.1/cgnat",
                "http://[::1]/loopback",
                "http://[fd00::1]/ula",
                "https://user:pass@amazon.com.br/dp/123",
                "http://metadata.google.internal/computeMetadata/v1/"
        );

        for (String url : ssrfUrls) {
            UnifiedOfferDto offer = buildOffer(
                    RetailerId.AMAZON,
                    DataSourceMode.REAL,
                    new BigDecimal("1200.00"),
                    new BigDecimal("2000.00"),
                    new BigDecimal("40.00"),
                    false,
                    BigDecimal.ZERO,
                    null,
                    new BigDecimal("4.9"),
                    true,
                    20,
                    true,
                    url
            );
            OfferQualityFilterEngine.EvaluationOutcome outcome = engine.evaluate(
                    offer, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
            );
            assertThat(outcome.approved()).as("URL deve ser bloqueada: %s", url).isFalse();
            assertThat(outcome.rejectionReasons()).contains("MISSING_OR_INVALID_AFFILIATE_URL");
        }
    }

    @Test
    void deveAprovarOfertaAmazonSiteStripeEAmznToComLojaOficialParaCompartilhamento() {
        LojaParceira amazonStore = new LojaParceira();
        amazonStore.setIdLoja("AMAZON");
        amazonStore.setAtiva(true);
        amazonStore.setConfiancaBase(new BigDecimal("92.00"));

        for (String affiliateUrl : List.of(
                "https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20",
                "https://amzn.to/4abcdef"
        )) {
            UnifiedOfferDto amazonOffer = buildOffer(
                    RetailerId.AMAZON,
                    DataSourceMode.REAL,
                    new BigDecimal("1599.00"),
                    new BigDecimal("2199.00"),
                    new BigDecimal("27.28"),
                    false,
                    BigDecimal.ZERO,
                    null,
                    new BigDecimal("4.9"),
                    true,
                    10,
                    true,
                    affiliateUrl
            );
            OfferQualityFilterEngine.EvaluationOutcome outcome = engine.evaluate(
                    amazonOffer, amazonStore, PriceStatisticsCalculator.PriceHistoryStats.empty(), now
            );
            assertThat(outcome.approved()).as("Oferta Amazon deve ser aprovada: %s", affiliateUrl).isTrue();
            assertThat(outcome.qualityScore()).isGreaterThan(new BigDecimal("60.00"));
        }

        // Cupom na Amazon soma +4.0 pontos mantendo aprovacao sem exigir cupom quando ausente
        UnifiedOfferDto noCoupon = buildOffer(
                RetailerId.AMAZON, DataSourceMode.REAL,
                new BigDecimal("1599.00"), new BigDecimal("2199.00"), new BigDecimal("27.28"),
                false, BigDecimal.ZERO, null, new BigDecimal("4.9"), true, 10, true,
                "https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20"
        );
        UnifiedOfferDto withCoupon = buildOffer(
                RetailerId.AMAZON, DataSourceMode.REAL,
                new BigDecimal("1599.00"), new BigDecimal("2199.00"), new BigDecimal("27.28"),
                false, BigDecimal.ZERO,
                new UnifiedOfferDto.Coupon("AMZ50", "R$ 50 OFF", new BigDecimal("50.00"), "FIXED", now.plusSeconds(3600)),
                new BigDecimal("4.9"), true, 10, true,
                "https://www.amazon.com.br/dp/B09V3KXJPB?tag=achoupromo0f-20"
        );
        var noCouponRes = engine.evaluate(noCoupon, amazonStore, PriceStatisticsCalculator.PriceHistoryStats.empty(), now);
        var withCouponRes = engine.evaluate(withCoupon, amazonStore, PriceStatisticsCalculator.PriceHistoryStats.empty(), now);
        assertThat(noCouponRes.approved()).isTrue();
        assertThat(withCouponRes.approved()).isTrue();
        assertThat(withCouponRes.qualityScore()).isGreaterThan(noCouponRes.qualityScore());
    }

    @Test
    void deveAprovarMelhoriaDePrecoOuCupomSemInflacaoDeOriginalERejeitarMetadeDoDobro() {
        PriceStatisticsCalculator.PriceHistoryStats promoMedianStats = new PriceStatisticsCalculator.PriceHistoryStats(
                new BigDecimal("500.00"),
                new BigDecimal("500.00"),
                new BigDecimal("499.00"),
                4,
                4,
                new BigDecimal("1000.00")
        );

        UnifiedOfferDto betterOffer = buildOffer(
                RetailerId.KABUM,
                DataSourceMode.REAL,
                new BigDecimal("450.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("55.00"),
                false,
                BigDecimal.ZERO,
                new UnifiedOfferDto.Coupon("ESQUENTA", "5% OFF", new BigDecimal("5"), "PERCENTAGE", now.plusSeconds(3600)),
                new BigDecimal("4.8"),
                true,
                20,
                true,
                "https://www.kabum.com.br/produto/1051918"
        );
        OfferQualityFilterEngine.EvaluationOutcome improved = engine.evaluate(betterOffer, store, promoMedianStats, now);
        assertThat(improved.approved()).isTrue();
        assertThat(improved.realDiscountVerified()).isTrue();
        assertThat(improved.realDiscountPercentage()).isGreaterThan(new BigDecimal("50.00"));

        UnifiedOfferDto inflatedFake = buildOffer(
                RetailerId.KABUM,
                DataSourceMode.REAL,
                new BigDecimal("520.00"),
                new BigDecimal("1500.00"),
                new BigDecimal("65.33"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.8"),
                true,
                20,
                true,
                "https://www.kabum.com.br/produto/1051918"
        );
        OfferQualityFilterEngine.EvaluationOutcome rejected = engine.evaluate(inflatedFake, store, promoMedianStats, now);
        assertThat(rejected.approved()).isFalse();
        assertThat(rejected.rejectionReasons()).anyMatch(r -> r.startsWith("FAKE_DISCOUNT_DETECTED"));
    }

    @Test
    void deveAprovarPromocaoEstavelDentroDaToleranciaDaMedianaERejeitarAltaOuOriginalInflado() {
        PriceStatisticsCalculator.PriceHistoryStats promoMedianStats = new PriceStatisticsCalculator.PriceHistoryStats(
                new BigDecimal("700.00"),
                new BigDecimal("700.00"),
                new BigDecimal("699.00"),
                5,
                5,
                new BigDecimal("1000.00")
        );

        // (a) Preco igual a mediana (700) com original plausivel (1000 -> 30% OFF) -> APPROVED com realDiscountVerified=false
        UnifiedOfferDto stablePromo = buildOffer(
                RetailerId.KABUM,
                DataSourceMode.REAL,
                new BigDecimal("700.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("30.00"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.8"),
                true,
                10,
                true,
                "https://www.kabum.com.br/produto/2001"
        );
        OfferQualityFilterEngine.EvaluationOutcome stableOutcome = engine.evaluate(stablePromo, store, promoMedianStats, now);
        assertThat(stableOutcome.approved()).isTrue();
        assertThat(stableOutcome.realDiscountVerified()).isFalse();
        assertThat(stableOutcome.realDiscountPercentage()).isEqualByComparingTo("30.00");

        // (b) Custo 6% acima da mediana (742 vs 700, tolerancia 2%) -> REJECTED com FAKE_DISCOUNT_DETECTED
        UnifiedOfferDto aboveTolerance = buildOffer(
                RetailerId.KABUM,
                DataSourceMode.REAL,
                new BigDecimal("742.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("25.80"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.8"),
                true,
                10,
                true,
                "https://www.kabum.com.br/produto/2002"
        );
        OfferQualityFilterEngine.EvaluationOutcome aboveOutcome = engine.evaluate(aboveTolerance, store, promoMedianStats, now);
        assertThat(aboveOutcome.approved()).isFalse();
        assertThat(aboveOutcome.rejectionReasons()).anyMatch(r -> r.startsWith("FAKE_DISCOUNT_DETECTED"));

        // (c) Original inflado (>1.02x medianOriginal = 1020) com preco na mediana -> REJECTED
        UnifiedOfferDto inflatedOriginal = buildOffer(
                RetailerId.KABUM,
                DataSourceMode.REAL,
                new BigDecimal("700.00"),
                new BigDecimal("1200.00"),
                new BigDecimal("41.67"),
                false,
                BigDecimal.ZERO,
                null,
                new BigDecimal("4.8"),
                true,
                10,
                true,
                "https://www.kabum.com.br/produto/2003"
        );
        OfferQualityFilterEngine.EvaluationOutcome inflatedOutcome = engine.evaluate(inflatedOriginal, store, promoMedianStats, now);
        assertThat(inflatedOutcome.approved()).isFalse();
        assertThat(inflatedOutcome.rejectionReasons()).anyMatch(r -> r.startsWith("FAKE_DISCOUNT_DETECTED"));
    }

    @Test
    void deveAprovarShopeeCuradaSemDadosInventadosERejeitarExpiradaOuSemEstoqueOuSemPrecoOriginal() {
        UnifiedOfferDto curatedValid = new UnifiedOfferDto(
                "shp-curated-1",
                RetailerId.SHOPEE,
                "SHOPEE_CURATED",
                DataSourceMode.REAL,
                "18699254225",
                null,
                "CREATINA-DARK-LAB-300G",
                "Creatina Monohidratada Pura 300g Dark Lab - 100% Pura",
                "https://shopee.com.br/product/1242044379/18699254225",
                "https://s.shopee.com.br/3VmSFnOUcg",
                "https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3",
                new UnifiedOfferDto.Pricing(
                        "BRL",
                        new BigDecimal("39.90"),
                        new BigDecimal("74.90"),
                        new BigDecimal("35.00"),
                        new BigDecimal("46.73"),
                        null,
                        null,
                        false,
                        BigDecimal.ZERO
                ),
                null,
                new UnifiedOfferDto.Category(null, "esporte-e-lazer"),
                new UnifiedOfferDto.Rating(new BigDecimal("4.9"), 73582, null),
                new UnifiedOfferDto.Seller("1242044379", "Dark Lab Oficial", true, "OFFICIAL_MALL"),
                null,
                new UnifiedOfferDto.Stock(true, null),
                new UnifiedOfferDto.Timestamps(now, now.plusSeconds(86400)),
                "sha256:creatina1"
        );
        OfferQualityFilterEngine.EvaluationOutcome ok = engine.evaluate(
                curatedValid, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now);
        assertThat(ok.approved()).isTrue();
        assertThat(ok.effectiveCostBrl()).isEqualByComparingTo("39.90");
        assertThat(ok.rejectionReasons()).isEmpty();

        // Expirada -> OFFER_ALREADY_EXPIRED
        UnifiedOfferDto expired = new UnifiedOfferDto(
                curatedValid.internalId(), curatedValid.retailer(), curatedValid.connectorSource(), curatedValid.dataSourceMode(),
                curatedValid.externalId(), curatedValid.eanGtin(), curatedValid.skuCanonical(), curatedValid.title(),
                curatedValid.urlOriginal(), curatedValid.urlAffiliate(), curatedValid.imageUrl(), curatedValid.pricing(),
                curatedValid.coupon(), curatedValid.category(), curatedValid.rating(), curatedValid.seller(),
                curatedValid.shipping(), curatedValid.stock(),
                new UnifiedOfferDto.Timestamps(now.minusSeconds(90000), now.minusSeconds(60)),
                curatedValid.contentHash()
        );
        assertThat(engine.evaluate(expired, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now)
                .rejectionReasons()).contains("OFFER_ALREADY_EXPIRED");

        // Sem estoque verificado -> OUT_OF_STOCK
        UnifiedOfferDto noStock = new UnifiedOfferDto(
                curatedValid.internalId(), curatedValid.retailer(), curatedValid.connectorSource(), curatedValid.dataSourceMode(),
                curatedValid.externalId(), curatedValid.eanGtin(), curatedValid.skuCanonical(), curatedValid.title(),
                curatedValid.urlOriginal(), curatedValid.urlAffiliate(), curatedValid.imageUrl(), curatedValid.pricing(),
                curatedValid.coupon(), curatedValid.category(), curatedValid.rating(), curatedValid.seller(),
                curatedValid.shipping(), null, curatedValid.timestamps(), curatedValid.contentHash()
        );
        assertThat(engine.evaluate(noStock, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now)
                .rejectionReasons()).contains("OUT_OF_STOCK");

        // Sem originalPrice verificado -> INSUFFICIENT_DISCOUNT_OR_REFERENCE_PRICE
        UnifiedOfferDto noOriginal = new UnifiedOfferDto(
                curatedValid.internalId(), curatedValid.retailer(), curatedValid.connectorSource(), curatedValid.dataSourceMode(),
                curatedValid.externalId(), curatedValid.eanGtin(), curatedValid.skuCanonical(), curatedValid.title(),
                curatedValid.urlOriginal(), curatedValid.urlAffiliate(), curatedValid.imageUrl(),
                new UnifiedOfferDto.Pricing("BRL", new BigDecimal("39.90"), null, null, null, null, null, false, BigDecimal.ZERO),
                curatedValid.coupon(), curatedValid.category(), curatedValid.rating(), curatedValid.seller(),
                curatedValid.shipping(), curatedValid.stock(), curatedValid.timestamps(), curatedValid.contentHash()
        );
        assertThat(engine.evaluate(noOriginal, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now)
                .rejectionReasons()).contains("INSUFFICIENT_DISCOUNT_OR_REFERENCE_PRICE");
    }

    @Test
    void deveExigirImagemHttpsParaShopeeEPontuarVendedorPreferido() {
        UnifiedOfferDto shopeeNoImg = new UnifiedOfferDto(
                "shp-no-img", RetailerId.SHOPEE, "SHOPEE_CURATED_12_12", DataSourceMode.REAL,
                "9988", null, null, "Fone 12.12 Sem Imagem",
                "https://shopee.com.br/product/1/9988", "https://s.shopee.com.br/9988",
                null,
                new UnifiedOfferDto.Pricing("BRL", new BigDecimal("49.90"), new BigDecimal("99.90"),
                        new BigDecimal("50.00"), new BigDecimal("50.05"), null, null, false, BigDecimal.ZERO),
                null, new UnifiedOfferDto.Category(null, "audio-e-video"),
                new UnifiedOfferDto.Rating(new BigDecimal("4.8"), 50, 100),
                new UnifiedOfferDto.Seller("1", "Loja Preferida", false, "PREFERRED"),
                null, new UnifiedOfferDto.Stock(true, 5),
                new UnifiedOfferDto.Timestamps(now, now.plusSeconds(3600)), "hash-no-img"
        );
        var noImgOutcome = engine.evaluate(shopeeNoImg, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now);
        assertThat(noImgOutcome.approved()).isFalse();
        assertThat(noImgOutcome.rejectionReasons()).contains("MISSING_OR_INVALID_IMAGE_URL");

        UnifiedOfferDto shopeeSsrfImg = new UnifiedOfferDto(
                "shp-ssrf-img", shopeeNoImg.retailer(), shopeeNoImg.connectorSource(), shopeeNoImg.dataSourceMode(),
                "9989", null, null, shopeeNoImg.title(), shopeeNoImg.urlOriginal(), shopeeNoImg.urlAffiliate(),
                "https://169.254.169.254/img.jpg", shopeeNoImg.pricing(), shopeeNoImg.coupon(), shopeeNoImg.category(),
                shopeeNoImg.rating(), shopeeNoImg.seller(), shopeeNoImg.shipping(), shopeeNoImg.stock(),
                shopeeNoImg.timestamps(), "hash-ssrf-img"
        );
        assertThat(engine.evaluate(shopeeSsrfImg, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now)
                .rejectionReasons()).contains("MISSING_OR_INVALID_IMAGE_URL");

        UnifiedOfferDto shopeePreferred = new UnifiedOfferDto(
                "shp-pref", shopeeNoImg.retailer(), shopeeNoImg.connectorSource(), shopeeNoImg.dataSourceMode(),
                "9990", null, null, shopeeNoImg.title(), shopeeNoImg.urlOriginal(), shopeeNoImg.urlAffiliate(),
                "https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3",
                shopeeNoImg.pricing(), shopeeNoImg.coupon(), shopeeNoImg.category(),
                shopeeNoImg.rating(), shopeeNoImg.seller(), shopeeNoImg.shipping(), shopeeNoImg.stock(),
                shopeeNoImg.timestamps(), "hash-pref"
        );
        UnifiedOfferDto shopeeRegular = new UnifiedOfferDto(
                "shp-reg", shopeeNoImg.retailer(), shopeeNoImg.connectorSource(), shopeeNoImg.dataSourceMode(),
                "9991", null, null, shopeeNoImg.title(), shopeeNoImg.urlOriginal(), shopeeNoImg.urlAffiliate(),
                shopeePreferred.imageUrl(), shopeeNoImg.pricing(), shopeeNoImg.coupon(), shopeeNoImg.category(),
                shopeeNoImg.rating(), new UnifiedOfferDto.Seller("2", "Loja Comum", false, null),
                shopeeNoImg.shipping(), shopeeNoImg.stock(), shopeeNoImg.timestamps(), "hash-reg"
        );
        var prefOutcome = engine.evaluate(shopeePreferred, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now);
        var regOutcome = engine.evaluate(shopeeRegular, store, PriceStatisticsCalculator.PriceHistoryStats.empty(), now);
        assertThat(prefOutcome.approved()).isTrue();
        assertThat(prefOutcome.qualityScore()).isGreaterThan(regOutcome.qualityScore());
    }

    private UnifiedOfferDto buildOffer(
            RetailerId retailer,
            DataSourceMode mode,
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            BigDecimal discountPct,
            boolean isInternational,
            BigDecimal estimatedTax,
            UnifiedOfferDto.Coupon coupon,
            BigDecimal averageStars,
            boolean officialStore,
            Integer availableQty,
            boolean inStock,
            String urlAffiliate
    ) {
        return new UnifiedOfferDto(
                "internal-1",
                retailer,
                retailer.name() + "_CONNECTOR",
                mode,
                "EXT-123",
                "7891234567890",
                "EAN-7891234567890",
                "Produto Teste",
                "https://loja.example.com/p/EXT-123",
                urlAffiliate,
                "https://cdn.example.com/img.jpg",
                new UnifiedOfferDto.Pricing(
                        "BRL",
                        currentPrice,
                        originalPrice,
                        originalPrice.subtract(currentPrice),
                        discountPct,
                        null,
                        null,
                        isInternational,
                        estimatedTax
                ),
                coupon,
                new UnifiedOfferDto.Category("10", "AUDIO"),
                new UnifiedOfferDto.Rating(averageStars, 120, 500),
                new UnifiedOfferDto.Seller("seller-1", "Loja Teste", officialStore, "PLATINUM"),
                new UnifiedOfferDto.Shipping(true, BigDecimal.ZERO, "FULL"),
                new UnifiedOfferDto.Stock(inStock, availableQty),
                new UnifiedOfferDto.Timestamps(now, now.plusSeconds(21600)),
                "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        );
    }
}
