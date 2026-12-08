package com.ecommerce.filtros;

import com.ecommerce.filtros.dto.FilterBatchRequest;
import com.ecommerce.filtros.dto.UnifiedOfferDto;
import com.ecommerce.filtros.model.DataSourceMode;
import com.ecommerce.filtros.model.RetailerId;
import com.ecommerce.filtros.repository.HistoricoPrecoOfertaRepository;
import com.ecommerce.filtros.repository.LoteAvaliacaoFiltroRepository;
import com.ecommerce.filtros.repository.OfertaExternaRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "filter.security.internal-api-key=secret-filter-test-key",
        "filter.rules.block-sandbox-offers=true",
        "filter.share-api.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FilterApiIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OfertaExternaRepository ofertaRepository;

    @Autowired
    private HistoricoPrecoOfertaRepository historicoRepository;

    @Autowired
    private LoteAvaliacaoFiltroRepository loteRepository;

    @Test
    @Order(1)
    void deveValidarActuatorFlywayAutenticacaoIdempotenciaEAntiFraudeHistorica() throws Exception {
        long historyBeforeTest = historicoRepository.count();

        // 1. Actuator e lista de 9 lojas populadas pelo Flyway V2
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.filterPipeline.status").value("UP"));

        // 2. Autenticacao interna obrigatoria nas rotas /api/v1/filter/**
        mockMvc.perform(get("/api/v1/filter/stores"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/filter/stores")
                        .header("X-Internal-Api-Key", "secret-filter-test-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(16)));

        // 3. Primeiro lote: envia oferta valida em modo REAL -> deve aprovar e persistir
        Instant now = Instant.now();
        String batch1Id = "batch-" + UUID.randomUUID();
        FilterBatchRequest batch1 = new FilterBatchRequest(
                batch1Id,
                now,
                "catalogo-promocoes",
                List.of(sampleRealOffer(
                        "SHP-IT-001",
                        new BigDecimal("199.90"),
                        new BigDecimal("299.90"),
                        new BigDecimal("33.34"),
                        "sha256:1111111111111111111111111111111111111111111111111111111111111111",
                        now
                ))
        );

        String idempotencyKey1 = "idem-" + UUID.randomUUID();
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", idempotencyKey1)
                        .header("X-Correlation-Id", "corr-e2e-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch1)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Correlation-Id", "corr-e2e-1"))
                .andExpect(jsonPath("$.summary.received").value(1))
                .andExpect(jsonPath("$.summary.approved").value(1))
                .andExpect(jsonPath("$.summary.rejected").value(0))
                .andExpect(jsonPath("$.results[0].status").value("APPROVED"))
                .andExpect(jsonPath("$.results[0].realDiscountVerified").value(false));

        long lotesAfterFirst = loteRepository.count();
        long historyAfterFirst = historicoRepository.count();

        // 4. Reenvio com mesma X-Idempotency-Key nao deve duplicar historico nem lote
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", idempotencyKey1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value(batch1Id))
                .andExpect(jsonPath("$.summary.approved").value(1));

        assertThat(loteRepository.count()).isEqualTo(lotesAfterFirst);
        assertThat(historicoRepository.count()).isEqualTo(historyAfterFirst);

        // Captura UUID gerado no UPSERT 1 e confirma fila pronta
        MvcResult offerRes = mockMvc.perform(get("/api/v1/filter/offers/by-store/SHOPEE/SHP-IT-001")
                        .header("X-Internal-Api-Key", "secret-filter-test-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filterStatus").value("APPROVED"))
                .andExpect(jsonPath("$.publicationStatus").value("PENDING"))
                .andExpect(jsonPath("$.installmentText").value("10x de R$ 19,99 sem juros"))
                .andReturn();
        JsonNode offerJson = objectMapper.readTree(offerRes.getResponse().getContentAsString());
        String persistedUuid = offerJson.get("id").asText();

        mockMvc.perform(get("/api/v1/filter/queue/ready")
                        .header("X-Internal-Api-Key", "secret-filter-test-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].externalId").value("SHP-IT-001"));

        // 5. Segundo lote: mesma loja+idExterno com preco quase identico (195.00) e originalPrice inflado (399.90)
        // Mediana 30d = 199.90 -> desconto real 2.45% -> REJEITADA por FAKE_DISCOUNT_DETECTED mantendo o mesmo UUID!
        FilterBatchRequest batch2 = new FilterBatchRequest(
                "batch-" + UUID.randomUUID(),
                now.plusSeconds(120),
                "catalogo-promocoes",
                List.of(sampleRealOffer(
                        "SHP-IT-001",
                        new BigDecimal("195.00"),
                        new BigDecimal("399.90"),
                        new BigDecimal("51.24"),
                        "sha256:2222222222222222222222222222222222222222222222222222222222222222",
                        now.plusSeconds(120)
                ))
        );

        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(0))
                .andExpect(jsonPath("$.summary.rejected").value(1))
                .andExpect(jsonPath("$.results[0].status").value("REJECTED"))
                .andExpect(jsonPath("$.results[0].realDiscountVerified").value(false))
                .andExpect(jsonPath("$.results[0].historicalAvgPrice30d").value(199.90));

        assertThat(ofertaRepository.findByIdLojaAndIdExterno("SHOPEE", "SHP-IT-001"))
                .isPresent()
                .get()
                .satisfies(o -> assertThat(o.getId().toString()).isEqualTo(persistedUuid));

        // 6. Consulta historico de precos e metricas consolidadas
        mockMvc.perform(get("/api/v1/filter/offers/" + persistedUuid + "/price-history")
                        .header("X-Internal-Api-Key", "secret-filter-test-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPoints").value(2))
                .andExpect(jsonPath("$.medianPrice30d").value(197.45))
                .andExpect(jsonPath("$.lowestPrice90d").value(195.00));

        mockMvc.perform(get("/api/v1/filter/metrics/summary")
                        .header("X-Internal-Api-Key", "secret-filter-test-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalPriceHistoryPoints").value(historyBeforeTest + 2));

        // 7. Terceiro lote com queda real >= 15% sobre a mediana 30d (197.45 -> 149.90) deve aprovar com realDiscountVerified=true
        FilterBatchRequest batch3 = new FilterBatchRequest(
                "batch-" + UUID.randomUUID(),
                now.plusSeconds(240),
                "catalogo-promocoes",
                List.of(sampleRealOffer(
                        "SHP-IT-001",
                        new BigDecimal("149.90"),
                        new BigDecimal("299.90"),
                        new BigDecimal("50.02"),
                        "sha256:3333333333333333333333333333333333333333333333333333333333333333",
                        now.plusSeconds(240)
                ))
        );

        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch3)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(1))
                .andExpect(jsonPath("$.results[0].realDiscountVerified").value(true));

        // 8. Quarta coleta da mesma oferta aprovada em andamento (mesmo contentHash e sem inflacao de originalPrice)
        // deve manter APPROVED e renovar expiraEm, sem reprovar falsamente por mediana == preco promocional
        Instant later = now.plusSeconds(600);
        UnifiedOfferDto ongoingPromo = sampleRealOffer(
                "SHP-IT-001",
                new BigDecimal("149.90"),
                new BigDecimal("299.90"),
                new BigDecimal("50.02"),
                "sha256:3333333333333333333333333333333333333333333333333333333333333333",
                later
        );
        FilterBatchRequest batch4 = new FilterBatchRequest(
                "batch-" + UUID.randomUUID(),
                later,
                "catalogo-promocoes",
                List.of(ongoingPromo)
        );
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch4)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(1))
                .andExpect(jsonPath("$.results[0].status").value("APPROVED"));

        assertThat(ofertaRepository.findByIdLojaAndIdExterno("SHOPEE", "SHP-IT-001"))
                .isPresent()
                .get()
                .satisfies(o -> assertThat(o.getExpiraEm()).isAfter(now.plusSeconds(21600)));
    }

    @Test
    @Order(2)
    void deveSuportarItensDuplicadosNoLotePercentualExtremoERotaInexistente404() throws Exception {
        Instant now = Instant.now();
        UnifiedOfferDto base1 = sampleRealOffer(
                "SHP-DUP-001",
                new BigDecimal("150.00"),
                new BigDecimal("300.00"),
                new BigDecimal("1500.00"),
                "sha256:4444444444444444444444444444444444444444444444444444444444444444",
                now
        );
        UnifiedOfferDto oferta1 = new UnifiedOfferDto(
                base1.internalId(), base1.retailer(), base1.connectorSource(), base1.dataSourceMode(),
                base1.externalId(), "7890000000999", "EAN-7890000000999", base1.title(),
                base1.urlOriginal(), base1.urlAffiliate(), base1.imageUrl(), base1.pricing(),
                base1.coupon(), base1.category(), base1.rating(), base1.seller(), base1.shipping(),
                base1.stock(), base1.timestamps(), base1.contentHash()
        );
        UnifiedOfferDto base2 = sampleRealOffer(
                "SHP-DUP-001",
                new BigDecimal("120.00"),
                new BigDecimal("300.00"),
                new BigDecimal("60.00"),
                "sha256:5555555555555555555555555555555555555555555555555555555555555555",
                now
        );
        UnifiedOfferDto oferta1Repetida = new UnifiedOfferDto(
                base2.internalId(), base2.retailer(), base2.connectorSource(), base2.dataSourceMode(),
                base2.externalId(), "7890000000999", "EAN-7890000000999", base2.title(),
                base2.urlOriginal(), base2.urlAffiliate(), base2.imageUrl(), base2.pricing(),
                base2.coupon(), base2.category(), base2.rating(), base2.seller(), base2.shipping(),
                base2.stock(), base2.timestamps(), base2.contentHash()
        );

        FilterBatchRequest batch = new FilterBatchRequest(
                "batch-dup-" + UUID.randomUUID(),
                now,
                "catalogo-promocoes",
                List.of(oferta1, oferta1Repetida)
        );

        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-dup-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.received").value(2))
                .andExpect(jsonPath("$.results[0].status").value("REJECTED"))
                .andExpect(jsonPath("$.results[1].status").value("APPROVED"));

        mockMvc.perform(get("/api/v1/filter/rota-inexistente")
                        .header("X-Internal-Api-Key", "secret-filter-test-key"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/filtros/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    @Order(3)
    void deveExpirarOfertasObsoletasQuandoFullStoreSyncEstiverAtivo() throws Exception {
        Instant now = Instant.now();
        UnifiedOfferDto offerOld = sampleRealOffer(
                "KBM-OLD-001",
                new BigDecimal("299.90"),
                new BigDecimal("499.90"),
                new BigDecimal("40.01"),
                "sha256:aaa111",
                now
        );
        FilterBatchRequest firstSync = new FilterBatchRequest(
                "batch-sync-1-" + UUID.randomUUID(),
                now,
                "catalogo-promocoes",
                List.of(new UnifiedOfferDto(
                        offerOld.internalId(), RetailerId.KABUM, "KABUM_PUBLIC_CATALOG", DataSourceMode.REAL,
                        "KBM-OLD-001", null, "SKU-OLD", offerOld.title(),
                        offerOld.urlOriginal(), offerOld.urlAffiliate(), offerOld.imageUrl(), offerOld.pricing(),
                        offerOld.coupon(), offerOld.category(), offerOld.rating(), offerOld.seller(), offerOld.shipping(),
                        offerOld.stock(), offerOld.timestamps(), offerOld.contentHash()
                )),
                true
        );
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-sync-1-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(firstSync)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(1));

        UnifiedOfferDto offerNew = new UnifiedOfferDto(
                offerOld.internalId(), RetailerId.KABUM, "KABUM_PUBLIC_CATALOG", DataSourceMode.REAL,
                "KBM-NEW-002", null, "SKU-NEW", "Novo Produto KaBuM",
                offerOld.urlOriginal(), offerOld.urlAffiliate(), offerOld.imageUrl(), offerOld.pricing(),
                new UnifiedOfferDto.Coupon("ESQUENTA", "5% OFF", new BigDecimal("5"), "PERCENTAGE", now.plusSeconds(3600)),
                offerOld.category(), offerOld.rating(), offerOld.seller(), offerOld.shipping(),
                offerOld.stock(), offerOld.timestamps(), "sha256:bbb222"
        );
        FilterBatchRequest secondSync = new FilterBatchRequest(
                "batch-sync-2-" + UUID.randomUUID(),
                now.plusSeconds(1800),
                "catalogo-promocoes",
                List.of(offerNew),
                true
        );
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-sync-2-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(secondSync)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(1));

        assertThat(ofertaRepository.findByIdLojaAndIdExterno("KABUM", "KBM-OLD-001"))
                .isPresent()
                .get()
                .satisfies(o -> assertThat(o.getStatusFiltro().name()).isEqualTo("EXPIRED"));
        assertThat(ofertaRepository.findByIdLojaAndIdExterno("KABUM", "KBM-NEW-002"))
                .isPresent()
                .get()
                .satisfies(o -> {
                    assertThat(o.getStatusFiltro().name()).isEqualTo("APPROVED");
                    assertThat(o.getCodigoCupom()).isEqualTo("ESQUENTA");
                });

        // Oferta ja aprovada sem cupom (custo efetivo 299.90) que ganha cupom sem valor numerico (mesmo custo efetivo, hash novo)
        // deve permanecer APPROVED com codigo_cupom atualizado.
        UnifiedOfferDto acerNoCoupon = new UnifiedOfferDto(
                offerOld.internalId(), RetailerId.ACER, "VTEX_PUBLIC_API", DataSourceMode.REAL,
                "ACER-COUPON-001", null, "SKU-ACER", "Notebook Acer",
                offerOld.urlOriginal(), offerOld.urlAffiliate(), offerOld.imageUrl(), offerOld.pricing(),
                null,
                offerOld.category(), offerOld.rating(), offerOld.seller(), offerOld.shipping(),
                offerOld.stock(), offerOld.timestamps(), "sha256:acer111"
        );
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-acer-1-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new FilterBatchRequest(
                                "batch-acer-1-" + UUID.randomUUID(), now.plusSeconds(2100),
                                "catalogo-promocoes", List.of(acerNoCoupon), false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(1));

        UnifiedOfferDto gainCouponSamePrice = new UnifiedOfferDto(
                offerOld.internalId(), RetailerId.ACER, "VTEX_PUBLIC_API", DataSourceMode.REAL,
                "ACER-COUPON-001", null, "SKU-ACER", "Notebook Acer",
                offerOld.urlOriginal(), offerOld.urlAffiliate(), offerOld.imageUrl(), offerOld.pricing(),
                new UnifiedOfferDto.Coupon("PREBLACK", "Selo - Cupom PREBLACK", null, null, now.plusSeconds(7200)),
                offerOld.category(), offerOld.rating(), offerOld.seller(), offerOld.shipping(),
                offerOld.stock(), offerOld.timestamps(), "sha256:acer222"
        );
        FilterBatchRequest thirdSync = new FilterBatchRequest(
                "batch-sync-3-" + UUID.randomUUID(),
                now.plusSeconds(2400),
                "catalogo-promocoes",
                List.of(gainCouponSamePrice),
                true
        );
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-sync-3-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(thirdSync)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(1));

        assertThat(ofertaRepository.findByIdLojaAndIdExterno("ACER", "ACER-COUPON-001"))
                .isPresent()
                .get()
                .satisfies(o -> {
                    assertThat(o.getStatusFiltro().name()).isEqualTo("APPROVED");
                    assertThat(o.getCodigoCupom()).isEqualTo("PREBLACK");
                });
    }

    @Test
    @Order(4)
    void deveFiltrarOrdenarPorNovidadePrecoScoreCupomECategoriaPreservandoCriadoEm() throws Exception {
        Instant t0 = Instant.now();
        UnifiedOfferDto laptop = new UnifiedOfferDto(
                UUID.randomUUID().toString(), RetailerId.ACER, "VTEX_PUBLIC_API", DataSourceMode.REAL,
                "QRY-NOTE-1", null, "SKU-NOTE", "Notebook Gamer Predator Helios",
                "https://br-store.acer.com/p/1", "https://br-store.acer.com/p/1?utm_source=acho",
                "https://br-store.acer.com/1.jpg",
                new UnifiedOfferDto.Pricing("BRL", new BigDecimal("5999.00"), new BigDecimal("7999.00"),
                        new BigDecimal("2000.00"), new BigDecimal("25.00"), null, null, false, BigDecimal.ZERO),
                null,
                new UnifiedOfferDto.Category(null, "computadores"),
                new UnifiedOfferDto.Rating(new BigDecimal("4.8"), 120, 300),
                new UnifiedOfferDto.Seller("ACER", "Acer Oficial", true, "OFFICIAL_STORE"),
                new UnifiedOfferDto.Shipping(false, null, "OFFICIAL_STORE"),
                new UnifiedOfferDto.Stock(true, 10),
                new UnifiedOfferDto.Timestamps(t0, t0.plusSeconds(21600)),
                "sha256:qry1"
        );
        UnifiedOfferDto ssdWithCoupon = new UnifiedOfferDto(
                UUID.randomUUID().toString(), RetailerId.KABUM, "KABUM_PUBLIC_CATALOG", DataSourceMode.REAL,
                "QRY-SSD-2", null, "SKU-SSD", "SSD NVMe 1TB Kingston",
                "https://www.kabum.com.br/produto/2", "https://www.kabum.com.br/produto/2?utm_source=acho",
                "https://images.kabum.com.br/2.jpg",
                new UnifiedOfferDto.Pricing("BRL", new BigDecimal("349.00"), new BigDecimal("699.00"),
                        new BigDecimal("350.00"), new BigDecimal("50.07"), null, null, false, BigDecimal.ZERO),
                new UnifiedOfferDto.Coupon("SSD20", "Cupom SSD20", new BigDecimal("20.00"), "FIXED", t0.plusSeconds(3600)),
                new UnifiedOfferDto.Category(null, "informatica"),
                new UnifiedOfferDto.Rating(new BigDecimal("4.9"), 800, 2000),
                new UnifiedOfferDto.Seller("KABUM", "KaBuM! Oficial", true, "OFFICIAL_STORE"),
                new UnifiedOfferDto.Shipping(true, BigDecimal.ZERO, "OFFICIAL_STORE"),
                new UnifiedOfferDto.Stock(true, 30),
                new UnifiedOfferDto.Timestamps(t0, t0.plusSeconds(21600)),
                "sha256:qry2"
        );

        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-qry-1-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new FilterBatchRequest(
                                "batch-qry-1-" + UUID.randomUUID(), t0, "catalogo-promocoes",
                                List.of(laptop, ssdWithCoupon), false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.approved").value(2));

        var firstSave = ofertaRepository.findByIdLojaAndIdExterno("ACER", "QRY-NOTE-1").orElseThrow();
        Instant initialCreatedAt = firstSave.getCriadoEm();
        Instant initialUpdatedAt = firstSave.getAtualizadoEm();
        assertThat(initialCreatedAt).isNotNull();
        assertThat(firstSave.getCategoriaCanonica()).isEqualTo("computadores");

        // Reenvio identico (mesmo hash/preco/cupom) nao deve avancar atualizadoEm nem alterar criadoEm
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .header("X-Idempotency-Key", "idem-qry-2-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new FilterBatchRequest(
                                "batch-qry-2-" + UUID.randomUUID(), t0.plusSeconds(60), "catalogo-promocoes",
                                List.of(laptop), false))))
                .andExpect(status().isOk());

        var afterIdentical = ofertaRepository.findByIdLojaAndIdExterno("ACER", "QRY-NOTE-1").orElseThrow();
        assertThat(afterIdentical.getCriadoEm()).isEqualTo(initialCreatedAt);
        assertThat(afterIdentical.getAtualizadoEm()).isEqualTo(initialUpdatedAt);

        // Filtros combinados + sort
        mockMvc.perform(get("/api/v1/filter/offers")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .param("status", "APPROVED")
                        .param("onlyWithCoupon", "true")
                        .param("onlyFreeShipping", "true")
                        .param("category", "informatica,computadores")
                        .param("retailer", "KABUM,ACER")
                        .param("minPrice", "100")
                        .param("maxPrice", "1000")
                        .param("sort", "price_asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].externalId").value("QRY-SSD-2"))
                .andExpect(jsonPath("$.content[0].canonicalCategory").value("informatica"))
                .andExpect(jsonPath("$.content[0].couponCode").value("SSD20"))
                .andExpect(jsonPath("$.content[0].createdAt").isNotEmpty());

        mockMvc.perform(get("/api/v1/filter/offers")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .param("retailer", "KABUM,ACER")
                        .param("category", "informatica,computadores")
                        .param("sort", "price_desc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].externalId").value("QRY-NOTE-1"))
                .andExpect(jsonPath("$.content[1].externalId").value("QRY-SSD-2"));

        // Busca multi-token (tokens nao contiguos em qualquer ordem)
        mockMvc.perform(get("/api/v1/filter/offers")
                        .header("X-Internal-Api-Key", "secret-filter-test-key")
                        .param("search", "ssd 1tb"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].externalId").value("QRY-SSD-2"));
    }

    private UnifiedOfferDto sampleRealOffer(
            String externalId,
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            BigDecimal discountPct,
            String contentHash,
            Instant now
    ) {
        return new UnifiedOfferDto(
                UUID.randomUUID().toString(),
                RetailerId.SHOPEE,
                "SHOPEE_OPEN_API",
                DataSourceMode.REAL,
                externalId,
                "7899876543210",
                "EAN-7899876543210",
                "Fone Bluetooth JBL Tune 520BT",
                "https://shopee.com.br/product/1002/" + externalId,
                "https://s.shopee.com.br/" + externalId,
                "https://cf.shopee.com.br/file/jbl.jpg",
                new UnifiedOfferDto.Pricing(
                        "BRL",
                        currentPrice,
                        originalPrice,
                        originalPrice.subtract(currentPrice),
                        discountPct,
                        "10x de R$ 19,99 sem juros",
                        null,
                        false,
                        BigDecimal.ZERO
                ),
                null,
                new UnifiedOfferDto.Category("44", "AUDIO"),
                new UnifiedOfferDto.Rating(new BigDecimal("4.8"), 410, 3890),
                new UnifiedOfferDto.Seller("1002", "JBL Oficial", true, "OFFICIAL_MALL"),
                new UnifiedOfferDto.Shipping(true, BigDecimal.ZERO, "SHOPEE_XPRESS"),
                new UnifiedOfferDto.Stock(true, 25),
                new UnifiedOfferDto.Timestamps(now, now.plusSeconds(21600)),
                contentHash
        );
    }
}
