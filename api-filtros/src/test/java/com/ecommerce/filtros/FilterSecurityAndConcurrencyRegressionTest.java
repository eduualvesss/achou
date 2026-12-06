package com.ecommerce.filtros;

import com.ecommerce.filtros.dto.FilterBatchRequest;
import com.ecommerce.filtros.dto.UnifiedOfferDto;
import com.ecommerce.filtros.model.DataSourceMode;
import com.ecommerce.filtros.model.RetailerId;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:filtros_reg;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "filter.security.internal-api-key=secret-filter-reg-key",
        "filter.security.require-key=true",
        "filter.rules.block-sandbox-offers=true",
        "filter.share-api.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class FilterSecurityAndConcurrencyRegressionTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void deveLimitarLoteAcimaDeDuzentasOfertasSanitizarErroESuportarUpsertConcorrente() throws Exception {
        Instant now = Instant.now();
        List<UnifiedOfferDto> oversized = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            oversized.add(buildOffer("CAP-" + i, "7890000888" + String.format("%03d", i), now));
        }
        FilterBatchRequest bigBatch = new FilterBatchRequest("batch-cap-" + UUID.randomUUID(), now, "test", oversized);
        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-reg-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(bigBatch)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                        .header("X-Internal-Api-Key", "secret-filter-reg-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.mensagem").value("Corpo ou parametro de requisicao invalido"));

        int threads = 12;
        String sharedExternalId = "CONC-OFFER-" + UUID.randomUUID();
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                UnifiedOfferDto offer = buildOffer(sharedExternalId, "7890000999111", now);
                futures.add(pool.submit(() -> {
                    FilterBatchRequest req = new FilterBatchRequest(
                            "batch-conc-" + idx + "-" + UUID.randomUUID(),
                            now,
                            "catalogo-promocoes",
                            List.of(offer)
                    );
                    ready.countDown();
                    go.await();
                    return mockMvc.perform(post("/api/v1/filter/offers:evaluate-batch")
                                    .header("X-Internal-Api-Key", "secret-filter-reg-key")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(objectMapper.writeValueAsString(req)))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                }));
            }
            ready.await();
            go.countDown();
            for (Future<Integer> f : futures) {
                statuses.add(f.get());
            }
        }
        assertThat(statuses).containsOnly(200);
    }

    private UnifiedOfferDto buildOffer(String externalId, String ean, Instant now) {
        return new UnifiedOfferDto(
                UUID.randomUUID().toString(),
                RetailerId.AMAZON,
                "AMAZON_CREATORS",
                DataSourceMode.REAL,
                externalId,
                ean,
                "EAN-" + ean,
                "Monitor Gamer 27 QHD 144Hz",
                "https://www.amazon.com.br/dp/" + externalId,
                "https://www.amazon.com.br/dp/" + externalId,
                "https://m.media-amazon.com/images/I/test.jpg",
                new UnifiedOfferDto.Pricing(
                        "BRL",
                        new BigDecimal("120.00"),
                        new BigDecimal("300.00"),
                        new BigDecimal("180.00"),
                        new BigDecimal("60.00"),
                        "10x sem juros",
                        null,
                        false,
                        BigDecimal.ZERO
                ),
                null,
                new UnifiedOfferDto.Category("44", "INFORMATICA"),
                new UnifiedOfferDto.Rating(new BigDecimal("4.8"), 410, 3890),
                new UnifiedOfferDto.Seller("1002", "Amazon Oficial", true, "OFFICIAL_MALL"),
                new UnifiedOfferDto.Shipping(true, BigDecimal.ZERO, "PRIME"),
                new UnifiedOfferDto.Stock(true, 25),
                new UnifiedOfferDto.Timestamps(now, now.plusSeconds(21600)),
                "sha256:8888888888888888888888888888888888888888888888888888888888888888"
        );
    }
}
