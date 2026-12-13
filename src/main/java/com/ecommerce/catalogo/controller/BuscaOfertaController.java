package com.ecommerce.catalogo.controller;

import com.ecommerce.catalogo.controller.dto.AmazonSiteStripeOfferRequest;
import com.ecommerce.catalogo.controller.dto.MercadoLivreAffiliateOfferRequest;
import com.ecommerce.catalogo.controller.dto.ShopeeAffiliateOfferRequest;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.model.*;
import com.ecommerce.catalogo.integration.service.OfferSearchOrchestratorService;
import com.ecommerce.catalogo.integration.sync.AffiliateProviderSyncService;
import com.ecommerce.catalogo.integration.sync.ProviderSyncReport;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Endpoints de busca agregada de promoções multi-varejista, revalidação unitária
 * e despacho em lote para a API de Filtros.
 */
@RestController
@RequestMapping("/ofertas")
public class BuscaOfertaController {

    private final OfferSearchOrchestratorService orchestrator;
    private final AffiliateProviderSyncService syncService;

    public BuscaOfertaController(OfferSearchOrchestratorService orchestrator) {
        this(orchestrator, null);
    }

    @Autowired
    public BuscaOfertaController(OfferSearchOrchestratorService orchestrator, AffiliateProviderSyncService syncService) {
        this.orchestrator = orchestrator;
        this.syncService = syncService;
    }

    @GetMapping("/busca")
    public AggregatedSearchResponse buscar(
            @RequestParam(defaultValue = "") String termo,
            @RequestParam(required = false) String categoria,
            @RequestParam(required = false) BigDecimal descontoMin,
            @RequestParam(required = false) BigDecimal precoMax,
            @RequestParam(required = false) String lojas,
            @RequestParam(defaultValue = "true") boolean deduplicarEntreLojas,
            @RequestParam(defaultValue = "false") boolean enviarParaFiltro,
            @RequestParam(defaultValue = "1") int pagina,
            @RequestParam(defaultValue = "50") int limite
    ) {
        SearchCriteria criteria = buildCriteria(
                termo, categoria, descontoMin, precoMax, lojas, deduplicarEntreLojas, pagina, limite);
        return orchestrator.searchAcrossRetailers(criteria, enviarParaFiltro);
    }

    @PostMapping("/coletar-e-filtrar")
    public AggregatedSearchResponse coletarEFiltrar(
            @RequestParam(defaultValue = "") String termo,
            @RequestParam(required = false) String categoria,
            @RequestParam(required = false) BigDecimal descontoMin,
            @RequestParam(required = false) BigDecimal precoMax,
            @RequestParam(required = false) String lojas,
            @RequestParam(defaultValue = "true") boolean deduplicarEntreLojas,
            @RequestParam(defaultValue = "1") int pagina,
            @RequestParam(defaultValue = "50") int limite,
            @RequestParam(defaultValue = "false") boolean forcarAtualizacao
    ) {
        SearchCriteria criteria = buildCriteria(
                termo, categoria, descontoMin, precoMax, lojas, deduplicarEntreLojas, pagina, limite);
        return orchestrator.searchAcrossRetailers(criteria, true, forcarAtualizacao);
    }

    @GetMapping("/amazon/sitestripe-busca")
    public Map<String, Object> buscarSiteStripeAmazon(
            @RequestParam(defaultValue = "") String termo
    ) {
        return orchestrator.buildAmazonSiteStripeLinks(termo);
    }

    @PostMapping("/amazon/sitestripe")
    public ResponseEntity<Map<String, Object>> cadastrarOfertaSiteStripeAmazon(
            @Valid @RequestBody AmazonSiteStripeOfferRequest request
    ) {
        return ResponseEntity.ok(orchestrator.submitAmazonSiteStripeOffer(request));
    }

    @GetMapping({"/shopee/link-busca", "/shopee/sitestripe-busca"})
    public Map<String, Object> buscarLinkShopee(
            @RequestParam(defaultValue = "") String termo
    ) {
        return orchestrator.buildShopeeSearchLinks(termo);
    }

    @PostMapping("/shopee/manual")
    public ResponseEntity<Map<String, Object>> cadastrarOfertaManualShopee(
            @Valid @RequestBody ShopeeAffiliateOfferRequest request
    ) {
        return ResponseEntity.ok(orchestrator.submitShopeeManualOffer(request));
    }

    @PostMapping("/shopee/manual/lote")
    public ResponseEntity<Map<String, Object>> cadastrarLoteManualShopee(
            @RequestBody List<@Valid ShopeeAffiliateOfferRequest> requests
    ) {
        return ResponseEntity.ok(orchestrator.submitShopeeManualBatch(requests));
    }

    @PostMapping("/mercadolivre/manual")
    public ResponseEntity<Map<String, Object>> cadastrarOfertaManualMercadoLivre(
            @Valid @RequestBody MercadoLivreAffiliateOfferRequest request
    ) {
        return ResponseEntity.ok(orchestrator.submitMercadoLivreManualOffer(request));
    }

    @PostMapping("/mercadolivre/manual/lote")
    public ResponseEntity<Map<String, Object>> cadastrarLoteManualMercadoLivre(
            @RequestBody List<@Valid MercadoLivreAffiliateOfferRequest> requests
    ) {
        return ResponseEntity.ok(orchestrator.submitMercadoLivreManualBatch(requests));
    }

    @PostMapping("/sincronizar")
    public ResponseEntity<Map<String, Object>> sincronizarProvedores(
            @RequestParam(defaultValue = "ALL") String provedor,
            @RequestParam(required = false) Integer limite
    ) {
        if (syncService == null) {
            throw new RegraDeNegocioException("Serviço de sincronização de provedores não disponível");
        }
        List<ProviderSyncReport> reports = syncService.syncAll(provedor, limite);
        return ResponseEntity.ok(Map.of(
                "provedor", provedor,
                "totalProvedores", reports.size(),
                "reports", reports
        ));
    }

    @GetMapping("/{loja}/{idExterno}")
    public ResponseEntity<UnifiedOffer> obterOfertaNaLoja(
            @PathVariable String loja,
            @PathVariable String idExterno
    ) {
        RetailerId retailerId = RetailerId.fromPathOrParam(loja);
        try {
            return ResponseEntity.ok(orchestrator.getSingleOffer(retailerId, idExterno));
        } catch (ConnectorConfigurationException ex) {
            throw new RegraDeNegocioException(ex.getMessage());
        }
    }

    private SearchCriteria buildCriteria(
            String termo, String categoria, BigDecimal descontoMin, BigDecimal precoMax,
            String lojas, boolean deduplicarEntreLojas, int pagina, int limite
    ) {
        Set<RetailerId> selectedStores = new LinkedHashSet<>();
        if (lojas != null && !lojas.isBlank()) {
            for (String token : lojas.split(",")) {
                if (!token.isBlank()) {
                    selectedStores.add(RetailerId.fromPathOrParam(token));
                }
            }
        }
        int paginaSegura = Math.max(1, Math.min(pagina, 100));
        int limiteSeguro = Math.max(1, Math.min(limite, 100));
        return new SearchCriteria(
                termo, categoria, descontoMin, precoMax, selectedStores, deduplicarEntreLojas, paginaSegura, limiteSeguro);
    }
}

