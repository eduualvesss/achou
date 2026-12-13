package com.ecommerce.catalogo.integration.sync;

import com.ecommerce.catalogo.integration.connector.impl.lomadee.LomadeeCatalogConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.filter.FilterDispatchOutcome;
import com.ecommerce.catalogo.integration.filter.FilterServiceClient;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.ecommerce.catalogo.integration.model.SearchCriteria;
import com.ecommerce.catalogo.integration.model.UnifiedOffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class LomadeeSyncProvider implements AffiliateSyncProvider {

    private static final Logger log = LoggerFactory.getLogger(LomadeeSyncProvider.class);

    private final LomadeeCatalogConnector connector;
    private final FilterServiceClient filterServiceClient;
    private final Clock clock;

    public LomadeeSyncProvider(
            LomadeeCatalogConnector connector,
            FilterServiceClient filterServiceClient,
            Clock clock
    ) {
        this.connector = connector;
        this.filterServiceClient = filterServiceClient;
        this.clock = clock;
    }

    @Override
    public String providerCode() {
        return "LOMADEE";
    }

    @Override
    public RetailerId retailerId() {
        return RetailerId.LOMADEE;
    }

    @Override
    public ProviderSyncReport sync(int maxItems) {
        long startNs = System.nanoTime();
        String correlationId = UUID.randomUUID().toString();
        int safeLimit = Math.max(1, Math.min(200, maxItems));
        try {
            List<UnifiedOffer> offers = connector.search(
                    new SearchCriteria("", null, null, null, Set.of(RetailerId.LOMADEE), true, 1, safeLimit));
            FilterDispatchOutcome outcome = filterServiceClient.dispatchBatch(offers, correlationId, true);
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            int approved = outcome.approvedCount() != null ? outcome.approvedCount() : 0;
            int rejected = outcome.rejectedCount() != null ? outcome.rejectedCount() : 0;
            log.info("[SYNC][LOMADEE] correlationId={} fetched={} sent={} approved={} rejected={} status={} ({}ms)",
                    correlationId, offers.size(), outcome.sentOffersCount(), approved, rejected, outcome.status(), latencyMs);
            return new ProviderSyncReport(
                    providerCode(),
                    "SUCCESS",
                    offers.size(),
                    outcome.sentOffersCount(),
                    approved,
                    rejected,
                    latencyMs,
                    outcome.errorMessage() != null ? outcome.errorMessage() : "Sincronização Lomadee concluída",
                    clock.instant()
            );
        } catch (ConnectorConfigurationException cfgEx) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            log.info("[SYNC][LOMADEE] Pulado por configuração ({}ms): {}", latencyMs, cfgEx.getMessage());
            return new ProviderSyncReport(
                    providerCode(),
                    "SKIPPED_MISSING_CREDENTIALS",
                    0, 0, 0, 0,
                    latencyMs,
                    cfgEx.getMessage(),
                    clock.instant()
            );
        } catch (Exception ex) {
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            log.warn("[SYNC][LOMADEE] Falha isolada ({}ms): {}", latencyMs, ex.getMessage());
            return new ProviderSyncReport(
                    providerCode(),
                    "FAILED",
                    0, 0, 0, 0,
                    latencyMs,
                    ex.getMessage(),
                    clock.instant()
            );
        }
    }
}
