package com.ecommerce.catalogo.integration.sync;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Orquestra a sincronização dos provedores de afiliados de forma isolada:
 * falha ou ausência de credenciais em um provedor nunca interrompe os demais.
 */
@Service
public class AffiliateProviderSyncService {

    private static final Logger log = LoggerFactory.getLogger(AffiliateProviderSyncService.class);

    private final List<AffiliateSyncProvider> providers;
    private final IntegrationProperties properties;
    private final Clock clock;

    public AffiliateProviderSyncService(
            List<AffiliateSyncProvider> providers,
            IntegrationProperties properties,
            Clock clock
    ) {
        this.providers = providers != null ? List.copyOf(providers) : List.of();
        this.properties = properties;
        this.clock = clock;
    }

    public List<ProviderSyncReport> syncAll(String providerFilter, Integer maxOffersOverride) {
        int maxItems = maxOffersOverride != null && maxOffersOverride > 0
                ? maxOffersOverride
                : Math.max(1, properties.getSync().getMaxOffersPerProvider());
        String normalizedFilter = (providerFilter == null || providerFilter.isBlank() || "ALL".equalsIgnoreCase(providerFilter.trim()))
                ? null
                : providerFilter.trim().toUpperCase(Locale.ROOT).replace('-', '_');

        List<ProviderSyncReport> reports = new ArrayList<>();
        for (AffiliateSyncProvider provider : providers) {
            if (normalizedFilter != null && !normalizedFilter.equals(provider.providerCode())) {
                continue;
            }
            try {
                reports.add(provider.sync(maxItems));
            } catch (Exception ex) {
                log.error("[SYNC][{}] Erro inesperado isolado: {}", provider.providerCode(), ex.getMessage());
                reports.add(new ProviderSyncReport(
                        provider.providerCode(),
                        "FAILED",
                        0, 0, 0, 0,
                        0L,
                        ex.getMessage(),
                        clock.instant()
                ));
            }
        }
        return reports;
    }
}
