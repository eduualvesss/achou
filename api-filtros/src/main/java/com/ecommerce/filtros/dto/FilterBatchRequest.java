package com.ecommerce.filtros.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * Payload de entrada enviado pela API de Busca em POST /api/v1/filter/offers:evaluate-batch.
 */
public record FilterBatchRequest(
        @NotBlank(message = "batchId e obrigatorio")
        String batchId,
        Instant collectedAt,
        String sourceInstance,
        @NotNull(message = "offers nao pode ser nulo")
        @Size(max = 200, message = "Lote excede o limite maximo de 200 ofertas")
        List<UnifiedOfferDto> offers,
        Boolean fullStoreSync
) {
    public FilterBatchRequest(
            String batchId,
            Instant collectedAt,
            String sourceInstance,
            List<UnifiedOfferDto> offers
    ) {
        this(batchId, collectedAt, sourceInstance, offers, false);
    }
}
