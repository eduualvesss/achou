package com.ecommerce.catalogo.integration.connector.impl.lomadee;

import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.AbstractRetailerConnector;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.exception.ConnectorExecutionException;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Cliente HTTP oficial da API Lomadee v3 (https://api.lomadee.com.br)
 * com autenticação via header x-api-key, rate limit rigoroso (60 rpm global / 10 rpm produtos),
 * tratamento explícito de 401/403/429 e montagem oficial de deep links com mdasc.
 */
@Component
public class LomadeeApiClient {

    private final IntegrationProperties properties;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final LomadeeRateLimiter rateLimiter;

    @Autowired
    public LomadeeApiClient(
            IntegrationProperties properties,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper,
            LomadeeRateLimiter rateLimiter
    ) {
        this(properties, restClientBuilder.build(), objectMapper, rateLimiter);
    }

    public LomadeeApiClient(
            IntegrationProperties properties,
            RestClient restClient,
            ObjectMapper objectMapper,
            LomadeeRateLimiter rateLimiter
    ) {
        this.properties = properties;
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.rateLimiter = rateLimiter;
    }

    public LomadeeDtos.ChannelsResponse listChannels() {
        URI uri = UriComponentsBuilder.fromUriString(baseUrl() + "/affiliate/channels")
                .build().encode().toUri();
        return getJson(uri, "/affiliate/channels", "channels:read", false, LomadeeDtos.ChannelsResponse.class);
    }

    public LomadeeDtos.BrandsResponse listBrands(int page, int limit) {
        int safeLimit = Math.max(1, Math.min(20, limit));
        int safePage = Math.max(1, page);
        URI uri = UriComponentsBuilder.fromUriString(baseUrl() + "/affiliate/brands")
                .queryParam("page", safePage)
                .queryParam("limit", safeLimit)
                .build().encode().toUri();
        return getJson(uri, "/affiliate/brands", "brands:read", false, LomadeeDtos.BrandsResponse.class);
    }

    public LomadeeDtos.ProductsResponse fetchProducts(List<String> organizationIds, String search, int page, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        int safePage = Math.max(1, page);
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl() + "/affiliate/products")
                .queryParam("isAvailable", true)
                .queryParam("page", safePage)
                .queryParam("limit", safeLimit);
        if (organizationIds != null && !organizationIds.isEmpty()) {
            builder.queryParam("organizationIds", String.join(",", organizationIds));
        }
        if (search != null && !search.isBlank()) {
            builder.queryParam("search", search.trim());
        }
        URI uri = builder.build().encode().toUri();
        return getJson(uri, "/affiliate/products", "products:read", true, LomadeeDtos.ProductsResponse.class);
    }

    public LomadeeDtos.CampaignsResponse fetchActiveCampaigns(String organizationId, int limit) {
        int safeLimit = Math.max(1, Math.min(20, limit));
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl() + "/affiliate/campaigns")
                .queryParam("status", "onTime")
                .queryParam("limit", safeLimit);
        if (organizationId != null && !organizationId.isBlank()) {
            builder.queryParam("organizationId", organizationId.trim());
        }
        URI uri = builder.build().encode().toUri();
        return getJson(uri, "/affiliate/campaigns", "campaigns:read", false, LomadeeDtos.CampaignsResponse.class);
    }

    public LomadeeDtos.ShortenerResponse shortenCustomUrl(String organizationId, String targetUrl, String mdasc) {
        requireApiKey("/affiliate/shortener/url");
        rateLimiter.acquire(false);
        URI uri = UriComponentsBuilder.fromUriString(baseUrl() + "/affiliate/shortener/url")
                .build().encode().toUri();
        LomadeeDtos.ShortenerRequest payload = new LomadeeDtos.ShortenerRequest(
                organizationId, "Custom", targetUrl, mdasc);
        try {
            ResponseEntity<String> resp = restClient.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("x-api-key", properties.getLomadee().getApiKey().trim())
                    .body(payload)
                    .retrieve()
                    .toEntity(String.class);
            rateLimiter.updateFromHeaders(resp.getHeaders());
            String body = resp.getBody() == null ? "{}" : resp.getBody();
            return objectMapper.readValue(body, LomadeeDtos.ShortenerResponse.class);
        } catch (RestClientResponseException ex) {
            throw mapHttpError(ex, "/affiliate/shortener/url", "shortener:write");
        } catch (ConnectorExecutionException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ConnectorExecutionException(RetailerId.LOMADEE,
                    "Erro ao encurtar URL na Lomadee: " + ex.getMessage(), false, ex);
        }
    }

    public String buildOfficialDeepLink(String destinationUrl, String mdasc) {
        if (destinationUrl == null || destinationUrl.isBlank()) {
            throw new RegraDeNegocioException("URL de destino é obrigatória para gerar deep link Lomadee");
        }
        URI parsed = URI.create(destinationUrl.trim());
        String scheme = parsed.getScheme();
        if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                || parsed.getRawUserInfo() != null
                || AbstractRetailerConnector.isBlockedSsrfHost(parsed.getHost())) {
            throw new RegraDeNegocioException("URL de destino bloqueada para deep link Lomadee");
        }
        String channel = resolveChannelIdentifier();
        if (channel == null) {
            throw new ConnectorConfigurationException(RetailerId.LOMADEE,
                    "LOMADEE_CHANNEL_SLUG ou LOMADEE_SOURCE_ID não configurado para deep link");
        }
        String safeMdasc = (mdasc == null || mdasc.isBlank()) ? "acho" : mdasc.trim().replaceAll("[^a-zA-Z0-9_-]", "_");
        return "https://lmdee.link/deep/"
                + URLEncoder.encode(channel, StandardCharsets.UTF_8).replace("+", "%20")
                + "?url=" + URLEncoder.encode(parsed.toString(), StandardCharsets.UTF_8)
                + "&mdasc=" + URLEncoder.encode(safeMdasc, StandardCharsets.UTF_8);
    }

    public String resolveChannelIdentifier() {
        String slug = properties.getLomadee().getChannelSlug();
        if (slug != null && !slug.isBlank()) {
            return slug.trim();
        }
        String sourceId = properties.getLomadee().getSourceId();
        if (sourceId != null && !sourceId.isBlank()) {
            return sourceId.trim();
        }
        return null;
    }

    private <T> T getJson(URI uri, String routePath, String requiredScope, boolean productsEndpoint, Class<T> responseType) {
        requireApiKey(routePath);
        rateLimiter.acquire(productsEndpoint);
        try {
            ResponseEntity<String> resp = restClient.get()
                    .uri(uri)
                    .header("x-api-key", properties.getLomadee().getApiKey().trim())
                    .retrieve()
                    .toEntity(String.class);
            rateLimiter.updateFromHeaders(resp.getHeaders());
            String body = resp.getBody() == null ? "{}" : resp.getBody();
            return objectMapper.readValue(body, responseType);
        } catch (RestClientResponseException ex) {
            rateLimiter.updateFromHeaders(ex.getResponseHeaders());
            throw mapHttpError(ex, routePath, requiredScope);
        } catch (ConnectorExecutionException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ConnectorExecutionException(RetailerId.LOMADEE,
                    "Erro ao processar resposta Lomadee na rota " + routePath + ": " + ex.getMessage(), false, ex);
        }
    }

    private void requireApiKey(String routePath) {
        String apiKey = properties.getLomadee().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new ConnectorConfigurationException(RetailerId.LOMADEE,
                    "LOMADEE_API_KEY não configurada para acessar " + routePath);
        }
    }

    private RuntimeException mapHttpError(RestClientResponseException ex, String routePath, String requiredScope) {
        int code = ex.getStatusCode().value();
        if (code == 401) {
            return new ConnectorExecutionException(RetailerId.LOMADEE,
                    "Lomadee 401 Unauthorized na rota " + routePath
                            + " (escopo " + requiredScope + "): verifique LOMADEE_API_KEY (formato lmd_production_...)",
                    false, ex);
        }
        if (code == 403) {
            return new ConnectorExecutionException(RetailerId.LOMADEE,
                    "Lomadee 403 Forbidden na rota " + routePath
                            + ": API key sem permissão/escopo '" + requiredScope + "'",
                    false, ex);
        }
        if (code == 429) {
            return ex;
        }
        boolean retryable = code == 408 || code >= 500;
        return new ConnectorExecutionException(RetailerId.LOMADEE,
                "Lomadee HTTP " + code + " na rota " + routePath + ": " + ex.getStatusText(),
                retryable, ex);
    }

    private String baseUrl() {
        String url = properties.getLomadee().getApiUrl();
        if (url == null || url.isBlank()) {
            return "https://api.lomadee.com.br";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
