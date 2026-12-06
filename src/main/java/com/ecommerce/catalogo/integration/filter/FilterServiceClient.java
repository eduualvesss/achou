package com.ecommerce.catalogo.integration.filter;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.model.UnifiedOffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * Cliente HTTP responsável pelo envio de lotes normalizados para a API de Filtros
 * (POST /api/v1/filter/offers:evaluate-batch), com headers de idempotência, correlação,
 * retry curto para cold start e degradação graciosa.
 */
@Component
public class FilterServiceClient {

    public static final String EVALUATE_BATCH_PATH = "/api/v1/filter/offers:evaluate-batch";
    private static final long RETRY_DELAY_MS = 2000L;

    private static final Logger log = LoggerFactory.getLogger(FilterServiceClient.class);

    private final IntegrationProperties properties;
    private final RestClient restClient;
    private final Clock clock;
    private final String applicationName;

    @Autowired
    public FilterServiceClient(
            IntegrationProperties properties,
            @Qualifier("filterApiRestClientBuilder") RestClient.Builder restClientBuilder,
            Clock clock,
            @Value("${spring.application.name:catalogo-promocoes}") String applicationName
    ) {
        this.properties = properties;
        this.clock = clock;
        this.applicationName = applicationName;
        this.restClient = restClientBuilder.build();
    }

    public FilterDispatchOutcome dispatchBatch(List<UnifiedOffer> offers, String correlationId) {
        return dispatchBatch(offers, correlationId, false);
    }

    public FilterDispatchOutcome dispatchBatch(List<UnifiedOffer> offers, String correlationId, boolean fullStoreSync) {
        IntegrationProperties.FilterApi cfg = properties.getFilterApi();
        if (!cfg.isEnabled()) {
            return new FilterDispatchOutcome("SKIPPED_DISABLED", null, 0, null, null, null, null);
        }
        if (offers == null || offers.isEmpty()) {
            return new FilterDispatchOutcome("SKIPPED_EMPTY_OR_ALREADY_SEEN", null, 0, 0, 0, null, null);
        }

        String batchId = UUID.randomUUID().toString();
        String corrId = (correlationId == null || correlationId.isBlank()) ? batchId : correlationId;
        FilterBatchRequest requestPayload = new FilterBatchRequest(
                batchId,
                clock.instant(),
                applicationName,
                offers,
                fullStoreSync
        );

        int maxAttempts = Math.max(1, cfg.getRetryMaxAttempts());
        Exception lastEx = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                RestClient.RequestBodySpec req = restClient.post()
                        .uri(cfg.getBaseUrl() + EVALUATE_BATCH_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Idempotency-Key", batchId)
                        .header("X-Correlation-Id", corrId);

                if (cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
                    req.header("X-Internal-Api-Key", cfg.getApiKey());
                }

                FilterBatchResponse response = req.body(requestPayload)
                        .retrieve()
                        .body(FilterBatchResponse.class);

                int approved = response != null && response.summary() != null ? response.summary().approved() : 0;
                int rejected = response != null && response.summary() != null ? response.summary().rejected() : 0;

                return new FilterDispatchOutcome(
                        "SENT",
                        batchId,
                        offers.size(),
                        approved,
                        rejected,
                        null,
                        response
                );
            } catch (Exception ex) {
                lastEx = ex;
                if (attempt < maxAttempts && isTransientFailure(ex)) {
                    log.info("Tentativa {}/{} para API de Filtros falhou por erro transitorio ({}); aguardando {}ms",
                            attempt, maxAttempts, ex.getMessage(), RETRY_DELAY_MS);
                    try {
                        Thread.sleep(RETRY_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    break;
                }
            }
        }

        log.warn("Falha ao enviar lote {} para API de Filtros ({}): {}",
                batchId, cfg.getBaseUrl(), lastEx != null ? lastEx.getMessage() : "erro desconhecido");
        return new FilterDispatchOutcome(
                "FAILED_DEGRADED",
                batchId,
                offers.size(),
                null,
                null,
                lastEx != null ? lastEx.getMessage() : "erro desconhecido",
                null
        );
    }

    private static boolean isTransientFailure(Exception ex) {
        if (ex instanceof ResourceAccessException) {
            return true;
        }
        if (ex instanceof HttpServerErrorException serverEx) {
            int code = serverEx.getStatusCode().value();
            return code == 502 || code == 503 || code == 504;
        }
        return false;
    }
}
