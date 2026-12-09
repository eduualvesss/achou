package com.ecommerce.catalogo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "integration.local-simulators.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ExpansaoApiIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void deveExporActuatorHealthEListarTodasAsNoveLojasComStatusRealTransparente() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.retailerConnectors.details.totalRegistered").value(16));

        mockMvc.perform(get("/lojas"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(16)))
                .andExpect(jsonPath("$[0].retailer").value("SHOPEE"));
    }

    @Test
    void deveOperarGestaoDeConectoresBuscaAgregadaEmSandboxEManterRetrocompatibilidadeDeProdutos() throws Exception {
        // 1. AliExpress sem credenciais e sandbox=false não fabrica ofertas falsas; Shopee sem Open API usa catálogo curado
        mockMvc.perform(patch("/lojas/ALIEXPRESS/modo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sandboxMode\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operationalStatus").value("MISSING_CREDENTIALS"));

        mockMvc.perform(get("/ofertas/busca").param("lojas", "ALIEXPRESS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReturned").value(0))
                .andExpect(jsonPath("$.storeStatuses[0].status").value("SKIPPED_MISSING_CREDENTIALS"));

        mockMvc.perform(get("/lojas/SHOPEE/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operationalStatus").value("UP_REAL"));

        mockMvc.perform(get("/ofertas/busca").param("lojas", "SHOPEE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeStatuses[0].status").value("SUCCESS"));

        // 2. Ativa explicitamente sandbox em SHOPEE e AMAZON e executa busca deduplicada
        mockMvc.perform(patch("/lojas/SHOPEE/ativar").param("sandbox", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operationalStatus").value("UP_SANDBOX"));

        mockMvc.perform(patch("/lojas/AMAZON/ativar").param("sandbox", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operationalStatus").value("UP_SANDBOX"));

        mockMvc.perform(get("/ofertas/busca")
                        .param("termo", "Galaxy S24")
                        .param("lojas", "SHOPEE,AMAZON")
                        .param("deduplicarEntreLojas", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sandboxDataIncluded").value(true))
                .andExpect(jsonPath("$.totalReturned").value(1))
                .andExpect(jsonPath("$.offers[0].retailer").value("AMAZON"))
                .andExpect(jsonPath("$.offers[0].dataSourceMode").value("SANDBOX"))
                .andExpect(jsonPath("$.offers[0].skuCanonical").value("EAN-7891234567890"));

        // 3. Consulta individual de oferta em sandbox e desativação de loja
        mockMvc.perform(get("/ofertas/SHOPEE/2481920391"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retailer").value("SHOPEE"))
                .andExpect(jsonPath("$.dataSourceMode").value("SANDBOX"));

        mockMvc.perform(patch("/lojas/AMAZON/desativar"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.operationalStatus").value("DISABLED"));

        // 4. Retrocompatibilidade com o CRUD legado de produtos
        String novoProdutoJson = """
                {
                  "sku": "SKU-TEST-01",
                  "nome": "Teclado Mecanico ABNT2",
                  "preco": 299.90,
                  "ativo": true,
                  "tipoProduto": "FISICO",
                  "peso": 0.85,
                  "altura": 4.0,
                  "largura": 36.0,
                  "profundidade": 13.5
                }
                """;
        mockMvc.perform(post("/produtos")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(novoProdutoJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sku").value("SKU-TEST-01"));

        // 5. Tratamento HTTP semantico (sem 500 para rota inexistente, metodo invalido ou parametro invalido)
        mockMvc.perform(get("/rota-que-nao-existe"))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/lojas/SHOPEE/health"))
                .andExpect(status().isMethodNotAllowed());

        mockMvc.perform(get("/produtos/SKU-TEST-01/preco-final").param("quantidade", "abc"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void deveExporEndpointsShopeeLinkBuscaECadastroManualSemVazarSegredos() throws Exception {
        mockMvc.perform(get("/ofertas/shopee/link-busca").param("termo", "creatina"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retailer").value("SHOPEE"))
                .andExpect(jsonPath("$.searchUrl").value(startsWith("https://s.shopee.com.br/an_redir?origin_link=")))
                .andExpect(jsonPath("$.flashSaleUrl").value(startsWith("https://s.shopee.com.br/an_redir?origin_link=")))
                .andExpect(jsonPath("$.couponsUrl").value(startsWith("https://s.shopee.com.br/an_redir?origin_link=")))
                .andExpect(jsonPath("$.officialStoreUrl").value(startsWith("https://s.shopee.com.br/an_redir?origin_link=")))
                .andExpect(jsonPath("$.affiliatePortalUrl").value("https://affiliate.shopee.com.br/offer/custom_link"))
                .andExpect(jsonPath("$.affiliateAttributionIncluded").value(true))
                .andExpect(jsonPath("$.shareEnabled").value(true))
                .andExpect(jsonPath("$.recommendedSubId").value("achovitrine"))
                .andExpect(jsonPath("$.appSecret").doesNotExist())
                .andExpect(jsonPath("$.appId").doesNotExist())
                .andExpect(jsonPath("$.affiliateId").doesNotExist());

        mockMvc.perform(get("/ofertas/shopee/sitestripe-busca").param("termo", "air fryer"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retailer").value("SHOPEE"))
                .andExpect(jsonPath("$.searchUrl").value(startsWith("https://s.shopee.com.br/an_redir?origin_link=")))
                .andExpect(jsonPath("$.affiliateAttributionIncluded").value(true));

        String futureExpiresAt = java.time.Instant.now().plusSeconds(3600).toString();
        String validPayload = """
                {
                  "productUrl": "https://shopee.com.br/product/1242044379/18699254225",
                  "affiliateUrl": "https://s.shopee.com.br/3VmSFnOUcg",
                  "title": "Creatina Monohidratada Pura 300g Dark Lab - 100%% Pura",
                  "currentPrice": 39.90,
                  "originalPrice": 74.90,
                  "imageUrl": "https://down-br.img.susercontent.com/file/br-11134207-820l8-ms0du9lcw8p1d3",
                  "category": "esporte-e-lazer",
                  "inStock": true,
                  "officialStore": true,
                  "rating": 4.9,
                  "reviewsCount": 73582,
                  "expiresAt": "%s",
                  "sendToFilter": false
                }
                """.formatted(futureExpiresAt);

        mockMvc.perform(post("/ofertas/shopee/manual")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retailer").value("SHOPEE"))
                .andExpect(jsonPath("$.offer.externalId").value("18699254225"))
                .andExpect(jsonPath("$.offer.connectorSource").value("SHOPEE_CURATED"))
                .andExpect(jsonPath("$.offer.urlAffiliate").value("https://s.shopee.com.br/3VmSFnOUcg"))
                .andExpect(jsonPath("$.filterDispatch.status").value("SKIPPED_BY_REQUEST"));

        String autoAffiliatePayload = """
                {
                  "productUrl": "https://shopee.com.br/product/1242044379/18699254225",
                  "title": "Creatina Monohidratada Pura 300g Dark Lab",
                  "currentPrice": 39.90,
                  "originalPrice": 74.90,
                  "expiresAt": "%s",
                  "sendToFilter": false
                }
                """.formatted(futureExpiresAt);

        mockMvc.perform(post("/ofertas/shopee/manual")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(autoAffiliatePayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer.urlAffiliate").value(startsWith("https://s.shopee.com.br/an_redir?origin_link=")));

        String invalidLinkPayload = """
                {
                  "productUrl": "https://shopee.com.br/product/1242044379/18699254225",
                  "affiliateUrl": "https://shopee.com.br/product/1242044379/18699254225",
                  "title": "Creatina",
                  "currentPrice": 39.90,
                  "expiresAt": "%s",
                  "sendToFilter": false
                }
                """.formatted(futureExpiresAt);

        mockMvc.perform(post("/ofertas/shopee/manual")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidLinkPayload))
                .andExpect(status().isBadRequest());
    }
}

