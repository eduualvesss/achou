package com.ecommerce.catalogo.integration.sync;

import com.ecommerce.catalogo.integration.model.RetailerId;

/**
 * Contrato desacoplado de provedor de sincronização de afiliados (ex.: LOMADEE, MERCADO_LIVRE).
 */
public interface AffiliateSyncProvider {

    String providerCode();

    RetailerId retailerId();

    ProviderSyncReport sync(int maxItems);
}
