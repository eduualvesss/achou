package com.ecommerce.catalogo.integration.sync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Job agendado que executa os provedores LOMADEE e MERCADO_LIVRE isoladamente.
 */
@Component
@ConditionalOnProperty(name = "integration.sync.enabled", havingValue = "true")
public class AffiliateSyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(AffiliateSyncScheduler.class);

    private final AffiliateProviderSyncService syncService;

    public AffiliateSyncScheduler(AffiliateProviderSyncService syncService) {
        this.syncService = syncService;
    }

    @Scheduled(cron = "${integration.sync.cron:0 */30 * * * *}")
    public void runScheduledSync() {
        List<ProviderSyncReport> reports = syncService.syncAll("ALL", null);
        for (ProviderSyncReport r : reports) {
            log.info("[SCHEDULER][{}] status={} fetched={} sent={} approved={} rejected={}",
                    r.provider(), r.status(), r.fetched(), r.sent(), r.approved(), r.rejected());
        }
    }
}
