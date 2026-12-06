package com.ecommerce.catalogo;

import com.ecommerce.catalogo.config.InternalApiKeyAuthFilter;
import com.ecommerce.catalogo.controller.dto.ProdutoRequest;
import com.ecommerce.catalogo.exception.EstoqueInsuficienteException;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.service.EstoqueService;
import com.ecommerce.catalogo.service.ProdutoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "integration.local-simulators.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("local")
class SecurityAndConcurrencyRegressionTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProdutoService produtoService;

    @Autowired
    private EstoqueService estoqueService;

    @Test
    void internalApiKeyAuthFilterDeveExigirChaveEmRotasProtegidasEFalharFechadoQuandoObrigatoria() throws Exception {
        InternalApiKeyAuthFilter withKey = new InternalApiKeyAuthFilter(objectMapper, "segredo-interno-2026", true);

        MockHttpServletRequest unauthReq = new MockHttpServletRequest("POST", "/produtos");
        MockHttpServletResponse unauthRes = new MockHttpServletResponse();
        withKey.doFilter(unauthReq, unauthRes, new MockFilterChain());
        assertThat(unauthRes.getStatus()).isEqualTo(401);

        MockHttpServletRequest badKeyReq = new MockHttpServletRequest("PATCH", "/lojas/SAMSUNG/desativar");
        badKeyReq.addHeader("X-Internal-Api-Key", "errada");
        MockHttpServletResponse badKeyRes = new MockHttpServletResponse();
        withKey.doFilter(badKeyReq, badKeyRes, new MockFilterChain());
        assertThat(badKeyRes.getStatus()).isEqualTo(401);

        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/produtos");
        okReq.addHeader("X-Internal-Api-Key", "segredo-interno-2026");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        withKey.doFilter(okReq, okRes, new MockFilterChain());
        assertThat(okRes.getStatus()).isEqualTo(200);

        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/actuator/health");
        MockHttpServletResponse healthRes = new MockHttpServletResponse();
        withKey.doFilter(healthReq, healthRes, new MockFilterChain());
        assertThat(healthRes.getStatus()).isEqualTo(200);

        InternalApiKeyAuthFilter failClosed = new InternalApiKeyAuthFilter(objectMapper, "", true);
        MockHttpServletRequest noCfgReq = new MockHttpServletRequest("POST", "/ofertas/coletar-e-filtrar");
        MockHttpServletResponse noCfgRes = new MockHttpServletResponse();
        failClosed.doFilter(noCfgReq, noCfgRes, new MockFilterChain());
        assertThat(noCfgRes.getStatus()).isEqualTo(503);
    }

    @Test
    void ssrfBlocklistDeveRejeitarLocalhostIpsPrivadosCgnatIpv6ECredenciais() {
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("localhost")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("sub.localhost")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("127.0.0.1")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("10.0.0.1")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("172.16.5.4")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("192.168.1.10")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("100.64.0.1")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("169.254.169.254")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("[::1]")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("fd00::1")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("metadata.google.internal")).isTrue();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("api.internal")).isTrue();

        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("www.samsung.com")).isFalse();
        assertThat(AbstractRetailerConnector.isBlockedSsrfHost("www.amazon.com.br")).isFalse();
    }

    @Test
    void precoFinalDeveRejeitarQuantidadeAcimaDoLimite() throws Exception {
        produtoService.cadastrar(new ProdutoRequest(
                "REG-LIM-1", "Produto Limite", new BigDecimal("50.00"), true,
                "DIGITAL", null, null, null, null, "https://example.com/dl", "STD"));

        mockMvc.perform(get("/produtos/REG-LIM-1/preco-final").param("quantidade", "10001"))
                .andExpect(status().isBadRequest());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> produtoService.cadastrar(new ProdutoRequest(
                "REG-JS-1", "Produto XSS Link", new BigDecimal("50.00"), true,
                "DIGITAL", null, null, null, null, "javascript:alert(1)", "STD")))
                .isInstanceOf(com.ecommerce.catalogo.exception.RegraDeNegocioException.class);
    }

    @Test
    void reservasEReposicoesConcorrentesNaoPodemPerderAtualizacoesOuNegativarEstoque() throws Exception {
        String sku = "REG-CONC-1";
        produtoService.cadastrar(new ProdutoRequest(
                sku, "Produto Concorrencia", new BigDecimal("99.90"), true,
                "DIGITAL", null, null, null, null, "https://example.com/c", "STD"));
        estoqueService.repor(sku, 10);

        int threads = 20;
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger conflictCount = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        estoqueService.reservar(sku, 1);
                        okCount.incrementAndGet();
                    } catch (EstoqueInsuficienteException ex) {
                        conflictCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(okCount.get()).isEqualTo(10);
        assertThat(conflictCount.get()).isEqualTo(10);
        assertThat(estoqueService.consultar(sku).getQuantidadeDisponivel()).isZero();

        // Reposicoes paralelas tambem devem somar exatamente sem lost updates
        int reporThreads = 10;
        try (ExecutorService pool = Executors.newFixedThreadPool(reporThreads)) {
            CountDownLatch ready = new CountDownLatch(reporThreads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < reporThreads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    estoqueService.repor(sku, 1);
                    return null;
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertThat(estoqueService.consultar(sku).getQuantidadeDisponivel()).isEqualTo(10);
    }
}
