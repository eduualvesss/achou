package com.ecommerce.catalogo.integration.sync;

import java.time.Instant;

/**
 * Resumo estruturado da execução isolada de um provedor de afiliados.
 */
public record ProviderSyncReport(
        String provider,
        String status,
        int fetched,
        int sent,
        int approved,
        int rejected,
        long latencyMs,
        String message,
        Instant syncedAt
) {
}
