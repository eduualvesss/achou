package com.ecommerce.filtros.service;

import com.ecommerce.filtros.config.FilterProperties;
import com.ecommerce.filtros.dto.*;
import com.ecommerce.filtros.exception.RecursoNaoEncontradoException;
import com.ecommerce.filtros.model.*;
import com.ecommerce.filtros.repository.*;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Servico de consulta, gestao da fila de publicacao, historico de precos,
 * configuracao por loja parceira e metricas consolidadas do filtro.
 */
@Service
@Transactional(readOnly = true)
public class FilterQueryService {

    private static final Set<String> SEARCH_STOPWORDS = Set.of(
            "de", "da", "do", "das", "dos", "para", "pra", "com", "sem", "e", "a", "o", "em", "no", "na"
    );
    private static final Pattern DIACRITICS = Pattern.compile("\\p{M}+");
    private static final String ACCENTED_CHARS = "áàâãäéèêëíìîïóòôõöúùûüç";
    private static final String PLAIN_CHARS = "aaaaaeeeeiiiiooooouuuuc";

    private final OfertaExternaRepository ofertaRepository;
    private final HistoricoPrecoOfertaRepository historicoRepository;
    private final LojaParceiraRepository lojaRepository;
    private final LoteAvaliacaoFiltroRepository loteRepository;
    private final ItemAvaliacaoFiltroRepository itemRepository;
    private final PriceStatisticsCalculator priceCalculator;
    private final FilterProperties properties;
    private final Clock clock;

    public FilterQueryService(
            OfertaExternaRepository ofertaRepository,
            HistoricoPrecoOfertaRepository historicoRepository,
            LojaParceiraRepository lojaRepository,
            LoteAvaliacaoFiltroRepository loteRepository,
            ItemAvaliacaoFiltroRepository itemRepository,
            PriceStatisticsCalculator priceCalculator,
            FilterProperties properties,
            Clock clock
    ) {
        this.ofertaRepository = ofertaRepository;
        this.historicoRepository = historicoRepository;
        this.lojaRepository = lojaRepository;
        this.loteRepository = loteRepository;
        this.itemRepository = itemRepository;
        this.priceCalculator = priceCalculator;
        this.properties = properties;
        this.clock = clock;
    }

    public Page<OfertaFiltradaResponse> listOffers(
            FilterStatus status,
            RetailerId retailer,
            DataSourceMode mode,
            BigDecimal minScore,
            Boolean onlyInStock,
            Boolean onlyNotExpired,
            String search,
            int page,
            int size
    ) {
        return listOffers(
                status,
                retailer != null ? List.of(retailer) : List.of(),
                List.of(),
                mode,
                minScore,
                null,
                null,
                onlyInStock,
                onlyNotExpired,
                null,
                null,
                search,
                "score",
                page,
                size
        );
    }

    public Page<OfertaFiltradaResponse> listOffers(
            FilterStatus status,
            List<RetailerId> retailers,
            List<String> categories,
            DataSourceMode mode,
            BigDecimal minScore,
            BigDecimal minPrice,
            BigDecimal maxPrice,
            Boolean onlyInStock,
            Boolean onlyNotExpired,
            Boolean onlyFreeShipping,
            Boolean onlyWithCoupon,
            String search,
            String sortParam,
            int page,
            int size
    ) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(200, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize, resolveSort(sortParam));

        Instant now = clock.instant();
        List<String> retailerNames = retailers == null ? List.of() : retailers.stream().map(RetailerId::name).toList();
        List<String> categorySlugs = categories == null ? List.of() : categories.stream()
                .map(CategoryTaxonomy::normalizeFilterSlug)
                .filter(s -> s != null && !s.isBlank())
                .toList();

        Specification<OfertaExterna> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("statusFiltro"), status));
            }
            if (!retailerNames.isEmpty()) {
                predicates.add(root.get("idLoja").in(retailerNames));
            }
            if (!categorySlugs.isEmpty()) {
                predicates.add(root.get("categoriaCanonica").in(categorySlugs));
            }
            if (mode != null) {
                predicates.add(cb.equal(root.get("modoOrigem"), mode));
            }
            if (minScore != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("scoreQualidade"), minScore));
            }
            if (minPrice != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("precoAtual"), minPrice));
            }
            if (maxPrice != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("precoAtual"), maxPrice));
            }
            if (Boolean.TRUE.equals(onlyInStock)) {
                predicates.add(cb.isTrue(root.get("emEstoque")));
            }
            if (Boolean.TRUE.equals(onlyNotExpired)) {
                predicates.add(cb.greaterThan(root.get("expiraEm"), now));
            }
            if (Boolean.TRUE.equals(onlyFreeShipping)) {
                predicates.add(cb.isTrue(root.get("freteGratis")));
            }
            if (Boolean.TRUE.equals(onlyWithCoupon)) {
                predicates.add(cb.or(
                        cb.and(cb.isNotNull(root.get("codigoCupom")), cb.notEqual(root.get("codigoCupom"), "")),
                        cb.isNotNull(root.get("valorCupom"))
                ));
            }
            if (search != null && !search.isBlank()) {
                String trimmed = search.trim();
                List<String> stems = extractSearchStems(trimmed);
                if (!stems.isEmpty()) {
                    var normalizedTitle = cb.function(
                            "translate",
                            String.class,
                            cb.lower(root.get("titulo")),
                            cb.literal(ACCENTED_CHARS),
                            cb.literal(PLAIN_CHARS)
                    );
                    List<Predicate> tokenOr = new ArrayList<>();
                    for (String stem : stems) {
                        String pattern = "%" + stem + "%";
                        tokenOr.add(cb.like(normalizedTitle, pattern));
                        tokenOr.add(cb.like(cb.lower(root.get("skuCanonico")), pattern));
                    }
                    tokenOr.add(cb.equal(root.get("eanGtin"), trimmed));
                    predicates.add(cb.or(tokenOr.toArray(Predicate[]::new)));
                }
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        return ofertaRepository.findAll(spec, pageable).map(OfertaFiltradaResponse::fromEntity);
    }

    private static List<String> extractSearchStems(String search) {
        String normalized = DIACRITICS.matcher(
                Normalizer.normalize(search, Normalizer.Form.NFD)
        ).replaceAll("").toLowerCase(Locale.ROOT);
        String[] rawTokens = normalized.split("\\s+");
        List<String> stems = new ArrayList<>();
        for (String raw : rawTokens) {
            String token = raw.replaceAll("[^a-z0-9]", "");
            if (token.length() < 2 || SEARCH_STOPWORDS.contains(token)) {
                continue;
            }
            stems.add(stemSearchToken(token));
            if (stems.size() >= 6) {
                break;
            }
        }
        return stems;
    }

    private static String stemSearchToken(String token) {
        String candidate = token;
        if (token.endsWith("oes") || token.endsWith("aes")) {
            candidate = token.substring(0, token.length() - 3);
        } else if (token.length() >= 4 && token.endsWith("s")) {
            candidate = token.substring(0, token.length() - 1);
        }
        return candidate.length() >= 3 ? candidate : token;
    }

    private static Sort resolveSort(String sortParam) {
        String key = sortParam == null ? "recent" : sortParam.trim().toLowerCase(Locale.ROOT);
        return switch (key) {
            case "price_asc", "price" -> Sort.by(
                    Sort.Order.asc("precoAtual"),
                    Sort.Order.desc("scoreQualidade"),
                    Sort.Order.desc("atualizadoEm")
            );
            case "price_desc" -> Sort.by(
                    Sort.Order.desc("precoAtual"),
                    Sort.Order.desc("scoreQualidade"),
                    Sort.Order.desc("atualizadoEm")
            );
            case "score", "heat", "destaque" -> Sort.by(
                    Sort.Order.desc("scoreQualidade"),
                    Sort.Order.desc("atualizadoEm"),
                    Sort.Order.desc("coletadoEm")
            );
            case "discount" -> Sort.by(
                    Sort.Order.desc("percentualDesconto").nullsLast(),
                    Sort.Order.desc("scoreQualidade"),
                    Sort.Order.desc("atualizadoEm")
            );
            default -> Sort.by(
                    Sort.Order.desc("atualizadoEm"),
                    Sort.Order.desc("scoreQualidade"),
                    Sort.Order.desc("coletadoEm")
            );
        };
    }

    public OfertaFiltradaResponse getOfferById(UUID id) {
        OfertaExterna offer = ofertaRepository.findById(id)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Oferta filtrada nao encontrada: " + id));
        return OfertaFiltradaResponse.fromEntity(offer);
    }

    public OfertaFiltradaResponse getOfferByStoreAndExternalId(RetailerId retailer, String externalId) {
        OfertaExterna offer = ofertaRepository.findByIdLojaAndIdExterno(retailer.name(), externalId)
                .orElseThrow(() -> new RecursoNaoEncontradoException(
                        "Oferta " + externalId + " nao encontrada para a loja " + retailer.name()));
        return OfertaFiltradaResponse.fromEntity(offer);
    }

    public HistoricoPrecoResponse getPriceHistory(UUID offerId) {
        OfertaExterna offer = ofertaRepository.findById(offerId)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Oferta filtrada nao encontrada: " + offerId));

        Instant now = clock.instant();
        Instant cutoff30d = now.minus(30, ChronoUnit.DAYS);
        Instant cutoff90d = now.minus(90, ChronoUnit.DAYS);

        List<HistoricoPrecoOferta> allPoints = historicoRepository.findByIdOfertaOrderByRegistradoEmDesc(offerId);
        List<HistoricoPrecoOferta> last90d = allPoints.stream()
                .filter(p -> p.getRegistradoEm() != null && !p.getRegistradoEm().isBefore(cutoff90d))
                .toList();
        PriceStatisticsCalculator.PriceHistoryStats stats = priceCalculator.computeStats(last90d, cutoff30d);

        List<HistoricoPrecoResponse.PricePoint> pointDtos = allPoints.stream()
                .map(HistoricoPrecoResponse.PricePoint::fromEntity)
                .toList();

        return new HistoricoPrecoResponse(
                offer.getId(),
                offer.getIdLoja(),
                offer.getIdExterno(),
                offer.getTitulo(),
                stats.avgPrice30d(),
                stats.medianPrice30d(),
                stats.lowestPrice90d(),
                pointDtos.size(),
                pointDtos
        );
    }

    public Page<OfertaFiltradaResponse> getReadyPublicationQueue(int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(200, Math.max(1, size));
        Pageable pageable = PageRequest.of(safePage, safeSize);
        return ofertaRepository.findReadyForPublicationQueue(
                FilterStatus.APPROVED,
                List.of(PublicationStatus.PENDING, PublicationStatus.DISPATCHED, PublicationStatus.FAILED_DISPATCH),
                clock.instant(),
                pageable
        ).map(OfertaFiltradaResponse::fromEntity);
    }

    @Transactional
    public OfertaFiltradaResponse updatePublicationStatus(UUID offerId, PublicationStatus newStatus) {
        OfertaExterna offer = ofertaRepository.findById(offerId)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Oferta filtrada nao encontrada: " + offerId));
        offer.setStatusPublicacao(newStatus);
        offer.setAtualizadoEm(clock.instant());
        return OfertaFiltradaResponse.fromEntity(ofertaRepository.save(offer));
    }

    public LoteAvaliacaoResponse getBatchById(String batchId) {
        LoteAvaliacaoFiltro lote = loteRepository.findFirstByBatchIdOrderByProcessadoEmDesc(batchId)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Lote de avaliacao nao encontrado: " + batchId));
        List<LoteAvaliacaoResponse.ItemResumo> items = itemRepository.findByIdLoteOrderByIdAsc(lote.getId()).stream()
                .map(i -> new LoteAvaliacaoResponse.ItemResumo(
                        i.getIdInternoBusca(),
                        i.getIdLoja(),
                        i.getIdExterno(),
                        i.getStatusAvaliacao().name(),
                        i.getModoOrigem().name(),
                        i.getMotivosRejeicao()
                ))
                .toList();

        return new LoteAvaliacaoResponse(
                lote.getId(),
                lote.getBatchId(),
                lote.getChaveIdempotencia(),
                lote.getCorrelationId(),
                lote.getInstanciaOrigem(),
                lote.getColetadoEm(),
                lote.getProcessadoEm(),
                lote.getTotalRecebidas(),
                lote.getTotalAprovadas(),
                lote.getTotalRejeitadas(),
                lote.getStatusEncaminhamentoShare(),
                items
        );
    }

    public List<LojaParceira> listStores() {
        return lojaRepository.findAllByOrderByIdLojaAsc();
    }

    @Transactional
    public LojaParceira updateStore(RetailerId retailer, AtualizarLojaRequest request) {
        LojaParceira loja = lojaRepository.findById(retailer.name())
                .orElseThrow(() -> new RecursoNaoEncontradoException("Loja parceira nao cadastrada: " + retailer.name()));
        if (request.ativa() != null) {
            loja.setAtiva(request.ativa());
        }
        if (request.rateLimitTps() != null) {
            loja.setRateLimitTps(request.rateLimitTps());
        }
        if (request.descontoMinimoOverride() != null) {
            loja.setDescontoMinimoOverride(request.descontoMinimoOverride());
        }
        if (request.confiancaBase() != null) {
            loja.setConfiancaBase(request.confiancaBase());
        }
        loja.setAtualizadoEm(clock.instant());
        return lojaRepository.save(loja);
    }

    public MetricasFiltroResponse getMetricsSummary() {
        Instant now = clock.instant();
        return new MetricasFiltroResponse(
                now,
                ofertaRepository.count(),
                ofertaRepository.countByStatusFiltro(FilterStatus.APPROVED),
                ofertaRepository.countByStatusFiltroAndEmEstoqueTrueAndExpiraEmAfter(FilterStatus.APPROVED, now),
                ofertaRepository.countByStatusFiltro(FilterStatus.REJECTED),
                ofertaRepository.countByStatusFiltro(FilterStatus.EXPIRED),
                ofertaRepository.countByModoOrigem(DataSourceMode.SANDBOX),
                ofertaRepository.countByModoOrigem(DataSourceMode.REAL),
                ofertaRepository.countByStatusPublicacao(PublicationStatus.PENDING)
                        + ofertaRepository.countByStatusPublicacao(PublicationStatus.DISPATCHED)
                        + ofertaRepository.countByStatusPublicacao(PublicationStatus.FAILED_DISPATCH),
                ofertaRepository.countByStatusPublicacao(PublicationStatus.PUBLISHED),
                historicoRepository.count(),
                loteRepository.count(),
                properties.getRules().isBlockSandboxOffers(),
                properties.getShareApi().isEnabled()
        );
    }
}
