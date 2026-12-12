package com.ecommerce.filtros.service;

import com.ecommerce.filtros.config.FilterProperties;
import com.ecommerce.filtros.dto.FilterBatchRequest;
import com.ecommerce.filtros.dto.FilterBatchResponse;
import com.ecommerce.filtros.dto.UnifiedOfferDto;
import com.ecommerce.filtros.model.*;
import com.ecommerce.filtros.repository.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Orquestrador principal de avaliacao em lote da API de Filtros:
 * garante idempotencia por X-Idempotency-Key, consulta serie historica 30d/90d,
 * aplica o motor anti-fraude, executa UPSERT em oferta_externa, grava historico e auditoria.
 */
@Service
public class FilterBatchEvaluationService {

    private static final Logger log = LoggerFactory.getLogger(FilterBatchEvaluationService.class);
    private static final BigDecimal TEN_PERCENT = new BigDecimal("0.90");
    private static final BigDecimal ZERO_2 = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    private static final BigDecimal MAX_SCORE = new BigDecimal("100.00");
    private static final BigDecimal MIN_PCT_5_2 = new BigDecimal("-999.99");
    private static final BigDecimal MAX_PCT_5_2 = new BigDecimal("999.99");
    private static final BigDecimal MIN_PCT_6_2 = new BigDecimal("-9999.99");
    private static final BigDecimal MAX_PCT_6_2 = new BigDecimal("9999.99");
    private static final BigDecimal MAX_STARS = new BigDecimal("5.00");
    private static final int JDBC_BATCH_SIZE = 50;
    private static final String INSERT_HISTORICO_SQL = """
            INSERT INTO historico_preco_oferta (
                id_oferta, preco_registrado, preco_original_informado, preco_com_cupom,
                imposto_estimado, custo_efetivo_brl, codigo_cupom, em_estoque, hash_conteudo, registrado_em
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String INSERT_ITEM_AVALIACAO_SQL = """
            INSERT INTO item_avaliacao_filtro (
                id_lote, id_oferta, id_interno_busca, id_loja, id_externo, modo_origem,
                preco_atual, custo_efetivo_brl, mediana_30d_usada, menor_90d_usado,
                score_qualidade, status_avaliacao, desconto_real_verificado, motivos_rejeicao, avaliado_em
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final FilterProperties properties;
    private final LojaParceiraRepository lojaRepository;
    private final OfertaExternaRepository ofertaRepository;
    private final HistoricoPrecoOfertaRepository historicoRepository;
    private final LoteAvaliacaoFiltroRepository loteRepository;
    private final ItemAvaliacaoFiltroRepository itemAvaliacaoRepository;
    private final PriceStatisticsCalculator priceCalculator;
    private final OfferQualityFilterEngine filterEngine;
    private final ShareServiceClient shareServiceClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final JdbcTemplate jdbcTemplate;

    public FilterBatchEvaluationService(
            FilterProperties properties,
            LojaParceiraRepository lojaRepository,
            OfertaExternaRepository ofertaRepository,
            HistoricoPrecoOfertaRepository historicoRepository,
            LoteAvaliacaoFiltroRepository loteRepository,
            ItemAvaliacaoFiltroRepository itemAvaliacaoRepository,
            PriceStatisticsCalculator priceCalculator,
            OfferQualityFilterEngine filterEngine,
            ShareServiceClient shareServiceClient,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager,
            JdbcTemplate jdbcTemplate
    ) {
        this.properties = properties;
        this.lojaRepository = lojaRepository;
        this.ofertaRepository = ofertaRepository;
        this.historicoRepository = historicoRepository;
        this.loteRepository = loteRepository;
        this.itemAvaliacaoRepository = itemAvaliacaoRepository;
        this.priceCalculator = priceCalculator;
        this.filterEngine = filterEngine;
        this.shareServiceClient = shareServiceClient;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.jdbcTemplate = jdbcTemplate;
    }

    public FilterBatchResponse evaluateBatch(
            FilterBatchRequest request,
            String idempotencyKeyHeader,
            String correlationIdHeader
    ) {
        final int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return transactionTemplate.execute(status ->
                        evaluateBatchInTransaction(request, idempotencyKeyHeader, correlationIdHeader));
            } catch (DataIntegrityViolationException | CannotAcquireLockException ex) {
                if (attempt == maxAttempts) {
                    throw ex;
                }
                log.warn("Conflito concorrente no lote {} (tentativa {}/{}), tentando novamente...",
                        request.batchId(), attempt, maxAttempts);
            }
        }
        throw new IllegalStateException("Falha inesperada ao avaliar lote concorrente");
    }

    private FilterBatchResponse evaluateBatchInTransaction(
            FilterBatchRequest request,
            String idempotencyKeyHeader,
            String correlationIdHeader
    ) {
        String idempotencyKey = (idempotencyKeyHeader != null && !idempotencyKeyHeader.isBlank())
                ? idempotencyKeyHeader.trim()
                : request.batchId();
        String correlationId = (correlationIdHeader != null && !correlationIdHeader.isBlank())
                ? correlationIdHeader.trim()
                : request.batchId();

        Optional<LoteAvaliacaoFiltro> existingBatch = loteRepository.findByChaveIdempotencia(idempotencyKey);
        if (existingBatch.isPresent()) {
            log.info("Lote idempotente reutilizado (key={}, batchId={})", idempotencyKey, request.batchId());
            return deserializeBatchResponse(existingBatch.get());
        }

        Instant now = clock.instant();
        Instant cutoff30d = now.minus(30, ChronoUnit.DAYS);
        Instant cutoff90d = now.minus(90, ChronoUnit.DAYS);

        List<UnifiedOfferDto> offers = request.offers() != null ? request.offers() : List.of();
        Map<String, LojaParceira> storeMap = loadStoreMap();
        Map<String, OfertaExterna> existingOffersByKey = preloadExistingOffers(offers);
        Map<UUID, List<HistoricoPrecoOferta>> historyByOfferId = preloadOfferHistory(existingOffersByKey.values(), cutoff90d);
        Map<String, List<HistoricoPrecoOferta>> eanHistoryCache = new HashMap<>();

        List<FilterBatchResponse.OfferEvaluationResult> evaluationResults = new ArrayList<>(offers.size());
        List<ItemAvaliacaoFiltro> auditItems = new ArrayList<>(offers.size());
        Map<String, OfertaExterna> offersToPersistByKey = new LinkedHashMap<>();
        List<HistoricoPrecoOferta> historyToInsert = new ArrayList<>();
        Map<String, OfertaExterna> approvedEntitiesByKey = new LinkedHashMap<>();
        Map<String, UnifiedOfferDto> approvedDtosByKey = new LinkedHashMap<>();

        UUID loteUuid = UUID.randomUUID();
        int approvedCount = 0;
        int rejectedCount = 0;

        for (UnifiedOfferDto offer : offers) {
            if (offer == null || offer.retailer() == null || offer.externalId() == null || offer.externalId().isBlank()) {
                rejectedCount++;
                evaluationResults.add(new FilterBatchResponse.OfferEvaluationResult(
                        offer != null ? offer.internalId() : null,
                        offer != null ? offer.externalId() : null,
                        offer != null ? offer.retailer() : null,
                        FilterStatus.REJECTED.name(),
                        BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                        false,
                        null,
                        null,
                        List.of("MALFORMED_OFFER_MISSING_RETAILER_OR_EXTERNAL_ID")
                ));
                continue;
            }

            String storeCode = offer.retailer().name();
            LojaParceira storeConfig = ensureStoreExists(storeMap, offer.retailer(), now);
            String compositeKey = storeCode + ":" + offer.externalId();
            OfertaExterna existingOffer = existingOffersByKey.get(compositeKey);

            List<HistoricoPrecoOferta> offerHistory = existingOffer != null
                    ? historyByOfferId.getOrDefault(existingOffer.getId(), List.of())
                    : List.of();

            if (offerHistory.isEmpty() && offer.eanGtin() != null && !offer.eanGtin().isBlank()) {
                offerHistory = eanHistoryCache.computeIfAbsent(
                        offer.eanGtin().trim(),
                        ean -> historicoRepository.findRecentByEanGtin(ean, cutoff90d)
                );
            }

            PriceStatisticsCalculator.PriceHistoryStats historyStats = priceCalculator.computeStats(offerHistory, cutoff30d);
            OfferQualityFilterEngine.EvaluationOutcome outcome = evaluateWithPromoContinuity(
                    offer, existingOffer, storeConfig, historyStats, now);

            if (outcome.approved()) {
                approvedCount++;
            } else {
                rejectedCount++;
            }

            OfertaExterna entity = upsertOfferEntity(existingOffer, offer, request.batchId(), outcome, historyStats, now);
            existingOffersByKey.put(compositeKey, entity);
            offersToPersistByKey.put(compositeKey, entity);

            if (shouldAppendHistory(offer, outcome, offerHistory, now)) {
                HistoricoPrecoOferta historyPoint = buildHistoryPoint(entity.getId(), offer, outcome, now);
                historyToInsert.add(historyPoint);
                historyByOfferId.computeIfAbsent(entity.getId(), k -> new ArrayList<>()).add(0, historyPoint);
            }

            if (outcome.approved()) {
                approvedEntitiesByKey.put(compositeKey, entity);
                approvedDtosByKey.put(compositeKey, offer);
            } else {
                approvedEntitiesByKey.remove(compositeKey);
                approvedDtosByKey.remove(compositeKey);
            }

            auditItems.add(buildAuditItem(loteUuid, entity.getId(), offer, outcome, historyStats, now));
            evaluationResults.add(new FilterBatchResponse.OfferEvaluationResult(
                    offer.internalId(),
                    offer.externalId(),
                    offer.retailer(),
                    outcome.status().name(),
                    outcome.qualityScore(),
                    outcome.realDiscountVerified(),
                    historyStats.avgPrice30d(),
                    historyStats.lowestPrice90d(),
                    outcome.rejectionReasons()
            ));
        }

        if (!offersToPersistByKey.isEmpty()) {
            ofertaRepository.saveAll(offersToPersistByKey.values());
            ofertaRepository.flush();
        }
        if (Boolean.TRUE.equals(request.fullStoreSync()) && !approvedEntitiesByKey.isEmpty()) {
            expireStaleApprovedOffersForSyncedStores(approvedEntitiesByKey, now);
        }
        if (!historyToInsert.isEmpty()) {
            batchInsertHistory(historyToInsert);
        }

        List<OfertaExterna> approvedEntities = new ArrayList<>(approvedEntitiesByKey.values());
        List<UnifiedOfferDto> approvedDtosForShare = new ArrayList<>(approvedDtosByKey.values());
        String shareStatus = shareServiceClient.publishApprovedOffers(request.batchId(), correlationId, approvedDtosForShare);
        if (!approvedEntities.isEmpty()) {
            updatePublicationStatusAfterDispatch(approvedEntities, shareStatus, now);
            ofertaRepository.saveAll(approvedEntities);
        }

        FilterBatchResponse response = new FilterBatchResponse(
                request.batchId(),
                now,
                new FilterBatchResponse.Summary(offers.size(), approvedCount, rejectedCount),
                evaluationResults
        );

        persistBatchAudit(loteUuid, request, idempotencyKey, correlationId, shareStatus, response, auditItems, now);
        return response;
    }

    private OfferQualityFilterEngine.EvaluationOutcome evaluateWithPromoContinuity(
            UnifiedOfferDto offer,
            OfertaExterna existingOffer,
            LojaParceira storeConfig,
            PriceStatisticsCalculator.PriceHistoryStats historyStats,
            Instant now
    ) {
        boolean isSandboxBlocked = properties.getRules().isBlockSandboxOffers()
                && (offer.dataSourceMode() != null ? offer.dataSourceMode() : DataSourceMode.REAL) == DataSourceMode.SANDBOX;
        boolean storeActive = storeConfig == null || storeConfig.isAtiva();
        boolean inStockNow = offer.stock() != null && offer.stock().inStock();
        boolean notExpired = offer.timestamps() == null || offer.timestamps().expiresAt() == null
                || offer.timestamps().expiresAt().isAfter(now);
        boolean notInflatedOriginal = existingOffer != null
                && (existingOffer.getPrecoOriginal() == null
                || (offer.pricing() != null && offer.pricing().originalPrice() != null
                && offer.pricing().originalPrice().compareTo(existingOffer.getPrecoOriginal()) <= 0));
        BigDecimal effectiveCost = priceCalculator.computeEffectiveCostBrl(offer, now);
        boolean sameOrBetterHash = existingOffer != null
                && (Objects.equals(existingOffer.getHashConteudo(), offer.contentHash())
                || (existingOffer.getCustoEfetivoBrl() != null
                && effectiveCost.compareTo(existingOffer.getCustoEfetivoBrl()) == 0
                && notExpired));
        boolean continuousApprovedPromo = existingOffer != null
                && existingOffer.getStatusFiltro() == FilterStatus.APPROVED
                && sameOrBetterHash
                && !isSandboxBlocked
                && storeActive
                && inStockNow
                && notInflatedOriginal;

        if (continuousApprovedPromo) {
            BigDecimal priceWithCoupon = priceCalculator.computePriceWithCoupon(offer, now);
            BigDecimal preservedScore = existingOffer.getScoreQualidade() != null
                    ? existingOffer.getScoreQualidade()
                    : BigDecimal.valueOf(70.00).setScale(2, RoundingMode.HALF_UP);
            boolean gainedNewCoupon = (existingOffer.getCodigoCupom() == null || existingOffer.getCodigoCupom().isBlank())
                    && offer.coupon() != null && offer.coupon().code() != null && !offer.coupon().code().isBlank();
            if (gainedNewCoupon) {
                preservedScore = preservedScore.add(new BigDecimal("4.00")).min(MAX_SCORE);
            }
            return new OfferQualityFilterEngine.EvaluationOutcome(
                    true,
                    FilterStatus.APPROVED,
                    preservedScore,
                    effectiveCost,
                    priceWithCoupon,
                    existingOffer.getDescontoRealCalculado(),
                    existingOffer.isDescontoRealVerificado(),
                    List.of()
            );
        }
        return filterEngine.evaluate(offer, storeConfig, historyStats, now);
    }

    private Map<String, LojaParceira> loadStoreMap() {
        Map<String, LojaParceira> map = new HashMap<>();
        for (LojaParceira loja : lojaRepository.findAll()) {
            map.put(loja.getIdLoja(), loja);
        }
        return map;
    }

    private LojaParceira ensureStoreExists(Map<String, LojaParceira> storeMap, RetailerId retailer, Instant now) {
        LojaParceira existing = storeMap.get(retailer.name());
        if (existing != null) {
            return existing;
        }
        LojaParceira created = new LojaParceira();
        created.setIdLoja(retailer.name());
        created.setNomeExibicao(retailer.getDisplayName());
        created.setAtiva(true);
        created.setRateLimitTps(new BigDecimal("5.00"));
        created.setConfiancaBase(new BigDecimal("80.00"));
        created.setCriadoEm(now);
        created.setAtualizadoEm(now);
        LojaParceira saved = lojaRepository.save(created);
        storeMap.put(saved.getIdLoja(), saved);
        return saved;
    }

    private Map<String, OfertaExterna> preloadExistingOffers(List<UnifiedOfferDto> offers) {
        Set<String> externalIds = new LinkedHashSet<>();
        for (UnifiedOfferDto offer : offers) {
            if (offer != null && offer.externalId() != null && !offer.externalId().isBlank()) {
                externalIds.add(offer.externalId());
            }
        }
        Map<String, OfertaExterna> map = new HashMap<>();
        if (externalIds.isEmpty()) {
            return map;
        }
        for (OfertaExterna existing : ofertaRepository.findByIdExternoIn(externalIds)) {
            map.put(existing.getIdLoja() + ":" + existing.getIdExterno(), existing);
        }
        return map;
    }

    private Map<UUID, List<HistoricoPrecoOferta>> preloadOfferHistory(Collection<OfertaExterna> existingOffers, Instant since) {
        if (existingOffers.isEmpty()) {
            return new HashMap<>();
        }
        List<UUID> ids = existingOffers.stream().map(OfertaExterna::getId).toList();
        List<HistoricoPrecoOferta> points = historicoRepository.findByIdOfertaInAndRegistradoEmAfterOrderByRegistradoEmDesc(ids, since);
        Map<UUID, List<HistoricoPrecoOferta>> grouped = new HashMap<>();
        for (HistoricoPrecoOferta p : points) {
            grouped.computeIfAbsent(p.getIdOferta(), k -> new ArrayList<>()).add(p);
        }
        return grouped;
    }

    private OfertaExterna upsertOfferEntity(
            OfertaExterna existing,
            UnifiedOfferDto dto,
            String batchId,
            OfferQualityFilterEngine.EvaluationOutcome outcome,
            PriceStatisticsCalculator.PriceHistoryStats historyStats,
            Instant now
    ) {
        BigDecimal previousCost = existing != null ? existing.getCustoEfetivoBrl() : null;
        BigDecimal previousPrice = existing != null ? existing.getPrecoAtual() : null;
        BigDecimal previousOriginal = existing != null ? existing.getPrecoOriginal() : null;
        String previousHash = existing != null ? existing.getHashConteudo() : null;
        String previousCoupon = existing != null ? existing.getCodigoCupom() : null;
        String previousCategory = existing != null ? existing.getCategoriaCanonica() : null;
        boolean previousInStock = existing != null && existing.isEmEstoque();
        FilterStatus previousStatus = existing != null ? existing.getStatusFiltro() : null;
        Instant previousUpdatedAt = existing != null ? existing.getAtualizadoEm() : null;
        PublicationStatus previousPubStatus = existing != null ? existing.getStatusPublicacao() : null;

        OfertaExterna entity = existing != null ? existing : new OfertaExterna();
        if (entity.getId() == null) {
            entity.setId(UUID.randomUUID());
        }
        entity.setIdLoja(dto.retailer().name());
        entity.setIdExterno(dto.externalId());
        entity.setFonteConector(truncate(dto.connectorSource(), 60));
        entity.setModoOrigem(dto.dataSourceMode() != null ? dto.dataSourceMode() : DataSourceMode.REAL);
        entity.setSkuCanonico(truncate(dto.skuCanonical(), 120));
        entity.setEanGtin(truncate(dto.eanGtin(), 20));
        entity.setTitulo(truncate(nonBlankOrDefault(dto.title(), "Oferta " + dto.externalId()), 500));
        String safeOrigUrl = nonBlankOrDefault(dto.urlOriginal(), "https://invalid.local/offer/" + dto.externalId());
        entity.setUrlOriginal(truncate(safeOrigUrl, 2048));
        entity.setUrlAfiliado(truncate(nonBlankOrDefault(dto.urlAffiliate(), safeOrigUrl), 2048));
        entity.setUrlImagem(truncate(dto.imageUrl(), 2048));

        String rawCanonicalCategory = dto.category() != null ? dto.category().canonicalCategory() : null;
        if (dto.category() != null) {
            entity.setCategoriaExternaId(truncate(dto.category().externalCategoryId(), 80));
        }
        entity.setCategoriaCanonica(truncate(CategoryTaxonomy.resolve(rawCanonicalCategory, entity.getTitulo()), 80));

        UnifiedOfferDto.Pricing p = dto.pricing();
        entity.setMoeda(p != null && p.currency() != null ? truncate(p.currency(), 3) : "BRL");
        entity.setPrecoAtual(p != null && p.currentPrice() != null ? p.currentPrice() : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
        entity.setPrecoOriginal(p != null ? p.originalPrice() : null);
        entity.setPrecoPix(p != null ? p.pixOrCashPrice() : null);
        entity.setTextoParcelamento(p != null ? truncate(p.installmentText(), 120) : null);
        entity.setDescontoAbsoluto(p != null ? p.discountAbsolute() : null);
        entity.setPercentualDesconto(p != null ? clampDecimal(p.discountPercentage(), MIN_PCT_5_2, MAX_PCT_5_2) : null);
        entity.setInternacional(p != null && p.isInternational());
        entity.setImpostoEstimado(p != null && p.estimatedImportTax() != null ? p.estimatedImportTax() : ZERO_2);

        entity.setCustoEfetivoBrl(outcome.effectiveCostBrl());
        entity.setDescontoRealCalculado(clampDecimal(outcome.realDiscountPercentage(), MIN_PCT_6_2, MAX_PCT_6_2));
        entity.setDescontoRealVerificado(outcome.realDiscountVerified());
        entity.setPrecoMedio30d(historyStats.avgPrice30d());
        entity.setPrecoMediana30d(historyStats.medianPrice30d());
        entity.setMenorPreco90d(historyStats.lowestPrice90d());

        if (dto.coupon() != null) {
            entity.setCodigoCupom(truncate(dto.coupon().code(), 60));
            entity.setDescricaoCupom(truncate(dto.coupon().discountDescription(), 255));
            entity.setTipoCupom(truncate(dto.coupon().discountType(), 20));
            entity.setValorCupom(dto.coupon().discountValue());
            entity.setCupomValidoAte(dto.coupon().validUntil());
        } else {
            entity.setCodigoCupom(null);
            entity.setDescricaoCupom(null);
            entity.setTipoCupom(null);
            entity.setValorCupom(null);
            entity.setCupomValidoAte(null);
        }

        if (dto.shipping() != null) {
            entity.setFreteGratis(dto.shipping().freeShipping());
            entity.setCustoFreteMinimo(dto.shipping().minShippingCost());
            entity.setTipoFulfillment(truncate(dto.shipping().fulfillmentType(), 40));
        }

        if (dto.rating() != null) {
            entity.setAvaliacaoMedia(clampDecimal(dto.rating().averageStars(), ZERO_2, MAX_STARS));
            entity.setTotalAvaliacoes(dto.rating().reviewsCount());
            entity.setTotalVendidos(dto.rating().soldCount());
        }

        if (dto.seller() != null) {
            entity.setVendedorIdExterno(truncate(dto.seller().externalSellerId(), 100));
            entity.setVendedorNome(truncate(dto.seller().name(), 200));
            entity.setLojaOficial(dto.seller().isOfficialStore());
            entity.setReputacaoVendedor(truncate(dto.seller().reputationLevel(), 50));
        }

        if (dto.stock() != null) {
            entity.setEstoqueDisponivel(dto.stock().availableQuantity());
            entity.setEmEstoque(dto.stock().inStock());
        } else {
            entity.setEmEstoque(false);
        }

        entity.setScoreQualidade(clampDecimal(outcome.qualityScore(), ZERO_2, MAX_SCORE));
        entity.setStatusFiltro(outcome.status());
        entity.setMotivosRejeicao(outcome.rejectionReasons().isEmpty() ? null : truncate(String.join(" | ", outcome.rejectionReasons()), 2048));
        entity.setUltimoLoteId(truncate(batchId, 64));

        String newHash = truncate(nonBlankOrDefault(dto.contentHash(), "hash-absent:" + dto.externalId()), 80);
        entity.setHashConteudo(newHash);

        Instant collectedAt = (dto.timestamps() != null && dto.timestamps().collectedAt() != null)
                ? dto.timestamps().collectedAt() : now;
        Instant expiresAt = (dto.timestamps() != null && dto.timestamps().expiresAt() != null)
                ? dto.timestamps().expiresAt() : now.plus(properties.getRules().getDefaultExpirationHours(), ChronoUnit.HOURS);

        entity.setColetadoEm(collectedAt);
        entity.setAvaliadoEm(now);
        entity.setExpiraEm(expiresAt);
        if (existing == null) {
            entity.setCriadoEm(now);
            entity.setAtualizadoEm(now);
        } else {
            if (entity.getCriadoEm() == null) {
                entity.setCriadoEm(existing.getColetadoEm() != null ? existing.getColetadoEm() : now);
            }
            boolean meaningfulChange = !Objects.equals(previousHash, newHash)
                    || decimalChanged(previousPrice, entity.getPrecoAtual())
                    || decimalChanged(previousOriginal, entity.getPrecoOriginal())
                    || !Objects.equals(previousCoupon, entity.getCodigoCupom())
                    || !Objects.equals(previousCategory, entity.getCategoriaCanonica())
                    || previousInStock != entity.isEmEstoque()
                    || previousStatus != outcome.status();
            if (meaningfulChange || previousUpdatedAt == null) {
                entity.setAtualizadoEm(now);
            } else {
                entity.setAtualizadoEm(previousUpdatedAt);
            }
        }

        if (!outcome.approved()) {
            entity.setStatusPublicacao(PublicationStatus.NOT_APPLICABLE);
        } else if (previousPubStatus == PublicationStatus.PUBLISHED && Objects.equals(previousHash, newHash)) {
            entity.setStatusPublicacao(PublicationStatus.PUBLISHED);
        } else if (previousPubStatus == PublicationStatus.PUBLISHED && previousCost != null
                && outcome.effectiveCostBrl().compareTo(previousCost.multiply(TEN_PERCENT)) > 0) {
            // Se ja publicada e nao houve queda de >= 10%, mantem status PUBLISHED (anti-spam)
            entity.setStatusPublicacao(PublicationStatus.PUBLISHED);
        } else {
            entity.setStatusPublicacao(PublicationStatus.PENDING);
        }

        return entity;
    }

    private boolean shouldAppendHistory(
            UnifiedOfferDto dto,
            OfferQualityFilterEngine.EvaluationOutcome outcome,
            List<HistoricoPrecoOferta> existingHistory,
            Instant now
    ) {
        if (dto.pricing() == null || dto.pricing().currentPrice() == null || dto.pricing().currentPrice().signum() <= 0) {
            return false;
        }
        if (existingHistory == null || existingHistory.isEmpty()) {
            return true;
        }
        HistoricoPrecoOferta latest = existingHistory.get(0);
        String newHash = dto.contentHash();
        if (newHash != null && !newHash.equals(latest.getHashConteudo())) {
            return true;
        }
        Instant dedupThreshold = now.minus(properties.getRules().getHistoryDedupMinutes(), ChronoUnit.MINUTES);
        return latest.getRegistradoEm() != null && latest.getRegistradoEm().isBefore(dedupThreshold);
    }

    private HistoricoPrecoOferta buildHistoryPoint(
            UUID offerId,
            UnifiedOfferDto dto,
            OfferQualityFilterEngine.EvaluationOutcome outcome,
            Instant now
    ) {
        HistoricoPrecoOferta point = new HistoricoPrecoOferta();
        point.setIdOferta(offerId);
        point.setPrecoRegistrado(dto.pricing().currentPrice());
        point.setPrecoOriginalInformado(dto.pricing().originalPrice());
        point.setPrecoComCupom(outcome.priceWithCoupon());
        point.setImpostoEstimado(dto.pricing().estimatedImportTax() != null ? dto.pricing().estimatedImportTax() : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
        point.setCustoEfetivoBrl(outcome.effectiveCostBrl());
        point.setCodigoCupom(dto.coupon() != null ? truncate(dto.coupon().code(), 60) : null);
        point.setEmEstoque(dto.stock() != null && dto.stock().inStock());
        point.setHashConteudo(truncate(dto.contentHash(), 80));
        point.setRegistradoEm(now);
        return point;
    }

    private void updatePublicationStatusAfterDispatch(List<OfertaExterna> approvedEntities, String shareStatus, Instant now) {
        for (OfertaExterna entity : approvedEntities) {
            if ("SENT".equals(shareStatus) && entity.getStatusPublicacao() == PublicationStatus.PENDING) {
                entity.setStatusPublicacao(PublicationStatus.DISPATCHED);
            } else if ("FAILED_DEGRADED".equals(shareStatus) && entity.getStatusPublicacao() == PublicationStatus.PENDING) {
                entity.setStatusPublicacao(PublicationStatus.FAILED_DISPATCH);
            }
        }
    }

    private static boolean decimalChanged(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return false;
        }
        if (a == null || b == null) {
            return true;
        }
        return a.compareTo(b) != 0;
    }

    private ItemAvaliacaoFiltro buildAuditItem(
            UUID loteId,
            UUID offerId,
            UnifiedOfferDto dto,
            OfferQualityFilterEngine.EvaluationOutcome outcome,
            PriceStatisticsCalculator.PriceHistoryStats historyStats,
            Instant now
    ) {
        ItemAvaliacaoFiltro item = new ItemAvaliacaoFiltro();
        item.setIdLote(loteId);
        item.setIdOferta(offerId);
        item.setIdInternoBusca(truncate(dto.internalId(), 64));
        item.setIdLoja(dto.retailer().name());
        item.setIdExterno(truncate(dto.externalId(), 100));
        item.setModoOrigem(dto.dataSourceMode() != null ? dto.dataSourceMode() : DataSourceMode.REAL);
        item.setPrecoAtual(dto.pricing() != null ? dto.pricing().currentPrice() : null);
        item.setCustoEfetivoBrl(outcome.effectiveCostBrl());
        item.setMediana30dUsada(historyStats.medianPrice30d());
        item.setMenor90dUsado(historyStats.lowestPrice90d());
        item.setScoreQualidade(clampDecimal(outcome.qualityScore(), ZERO_2, MAX_SCORE));
        item.setStatusAvaliacao(outcome.status());
        item.setDescontoRealVerificado(outcome.realDiscountVerified());
        item.setMotivosRejeicao(outcome.rejectionReasons().isEmpty() ? null : truncate(String.join(" | ", outcome.rejectionReasons()), 2048));
        item.setAvaliadoEm(now);
        return item;
    }

    private static BigDecimal clampDecimal(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value == null) {
            return null;
        }
        BigDecimal scaled = value.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(min) < 0) {
            return min;
        }
        if (scaled.compareTo(max) > 0) {
            return max;
        }
        return scaled;
    }

    private void persistBatchAudit(
            UUID loteUuid,
            FilterBatchRequest request,
            String idempotencyKey,
            String correlationId,
            String shareStatus,
            FilterBatchResponse response,
            List<ItemAvaliacaoFiltro> auditItems,
            Instant now
    ) {
        LoteAvaliacaoFiltro lote = new LoteAvaliacaoFiltro();
        lote.setId(loteUuid);
        lote.setBatchId(truncate(request.batchId(), 64));
        lote.setChaveIdempotencia(truncate(idempotencyKey, 100));
        lote.setCorrelationId(truncate(correlationId, 100));
        lote.setInstanciaOrigem(truncate(nonBlankOrDefault(request.sourceInstance(), "catalogo-promocoes"), 100));
        lote.setColetadoEm(request.collectedAt());
        lote.setProcessadoEm(now);
        lote.setTotalRecebidas(response.summary().received());
        lote.setTotalAprovadas(response.summary().approved());
        lote.setTotalRejeitadas(response.summary().rejected());
        lote.setStatusEncaminhamentoShare(shareStatus);
        lote.setPayloadRespostaJson(serializeBatchResponse(response));
        loteRepository.saveAndFlush(lote);

        if (!auditItems.isEmpty()) {
            batchInsertAuditItems(auditItems);
        }
    }

    private void expireStaleApprovedOffersForSyncedStores(Map<String, OfertaExterna> approvedEntitiesByKey, Instant now) {
        Set<String> syncedStores = approvedEntitiesByKey.values().stream()
                .map(OfertaExterna::getIdLoja)
                .collect(Collectors.toSet());
        if (syncedStores.isEmpty()) {
            return;
        }
        List<OfertaExterna> activeInStores = ofertaRepository.findByIdLojaInAndStatusFiltro(syncedStores, FilterStatus.APPROVED);
        List<OfertaExterna> toExpire = new ArrayList<>();
        for (OfertaExterna existing : activeInStores) {
            if (isManualOffer(existing, now)) {
                continue;
            }
            String key = existing.getIdLoja() + ":" + existing.getIdExterno();
            if (!approvedEntitiesByKey.containsKey(key)) {
                existing.setStatusFiltro(FilterStatus.EXPIRED);
                existing.setStatusPublicacao(PublicationStatus.NOT_APPLICABLE);
                existing.setExpiraEm(now);
                existing.setAtualizadoEm(now);
                toExpire.add(existing);
            }
        }
        if (!toExpire.isEmpty()) {
            ofertaRepository.saveAll(toExpire);
            log.info("Expiradas {} oferta(s) obsoleta(s) substituídas por nova coleta em {}",
                    toExpire.size(), syncedStores);
        }
    }

    private boolean isManualOffer(OfertaExterna existing, Instant now) {
        if ("SHOPEE_CURATED_12_12".equalsIgnoreCase(existing.getFonteConector())) {
            return true;
        }
        return existing.getExpiraEm() != null && existing.getExpiraEm().isAfter(now.plus(24, ChronoUnit.HOURS));
    }

    private void batchInsertHistory(List<HistoricoPrecoOferta> historyToInsert) {
        jdbcTemplate.batchUpdate(INSERT_HISTORICO_SQL, historyToInsert, JDBC_BATCH_SIZE, (ps, p) -> {
            ps.setObject(1, p.getIdOferta());
            ps.setBigDecimal(2, p.getPrecoRegistrado());
            ps.setBigDecimal(3, p.getPrecoOriginalInformado());
            ps.setBigDecimal(4, p.getPrecoComCupom());
            ps.setBigDecimal(5, p.getImpostoEstimado() != null ? p.getImpostoEstimado() : ZERO_2);
            ps.setBigDecimal(6, p.getCustoEfetivoBrl());
            ps.setString(7, p.getCodigoCupom());
            ps.setBoolean(8, p.isEmEstoque());
            ps.setString(9, p.getHashConteudo());
            ps.setTimestamp(10, Timestamp.from(p.getRegistradoEm()));
        });
    }

    private void batchInsertAuditItems(List<ItemAvaliacaoFiltro> auditItems) {
        jdbcTemplate.batchUpdate(INSERT_ITEM_AVALIACAO_SQL, auditItems, JDBC_BATCH_SIZE, (ps, item) -> {
            ps.setObject(1, item.getIdLote());
            if (item.getIdOferta() != null) {
                ps.setObject(2, item.getIdOferta());
            } else {
                ps.setNull(2, Types.OTHER);
            }
            ps.setString(3, item.getIdInternoBusca());
            ps.setString(4, item.getIdLoja());
            ps.setString(5, item.getIdExterno());
            ps.setString(6, item.getModoOrigem() != null ? item.getModoOrigem().name() : DataSourceMode.REAL.name());
            ps.setBigDecimal(7, item.getPrecoAtual());
            ps.setBigDecimal(8, item.getCustoEfetivoBrl());
            ps.setBigDecimal(9, item.getMediana30dUsada());
            ps.setBigDecimal(10, item.getMenor90dUsado());
            ps.setBigDecimal(11, item.getScoreQualidade());
            ps.setString(12, item.getStatusAvaliacao().name());
            ps.setBoolean(13, item.isDescontoRealVerificado());
            ps.setString(14, item.getMotivosRejeicao());
            ps.setTimestamp(15, Timestamp.from(item.getAvaliadoEm()));
        });
    }

    private String serializeBatchResponse(FilterBatchResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Falha ao serializar resposta do lote para auditoria", ex);
        }
    }

    private FilterBatchResponse deserializeBatchResponse(LoteAvaliacaoFiltro lote) {
        try {
            return objectMapper.readValue(lote.getPayloadRespostaJson(), FilterBatchResponse.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Falha ao recuperar resposta idempotente do lote " + lote.getBatchId(), ex);
        }
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value.trim() : fallback;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
