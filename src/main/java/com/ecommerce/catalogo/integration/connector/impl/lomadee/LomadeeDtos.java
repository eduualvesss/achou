package com.ecommerce.catalogo.integration.connector.impl.lomadee;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;

/**
 * DTOs fiéis aos payloads reais da API oficial da Lomadee (https://api.lomadee.com.br).
 */
public final class LomadeeDtos {

    private LomadeeDtos() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChannelsResponse(
            List<ChannelItem> data,
            Integer count
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChannelItem(
            String id,
            String name,
            Boolean active,
            String createdAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BrandsResponse(
            List<BrandItem> data,
            Pagination pagination
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Pagination(
            Integer page,
            Integer limit,
            Integer total,
            Integer totalPages
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BrandItem(
            String id,
            String name,
            String logo,
            String slug,
            String site,
            String segment,
            NetworkInfo network,
            List<BrandChannel> channels,
            CommissionInfo commission
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NetworkInfo(
            Boolean active,
            Boolean isPublic
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BrandChannel(
            String id,
            String name,
            List<String> shortUrls
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommissionInfo(
            BigDecimal value,
            String transfer
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProductsResponse(
            List<ProductItem> data
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProductItem(
            @JsonProperty("_id") String mongoId,
            String id,
            String organizationId,
            String name,
            String description,
            String url,
            Boolean available,
            List<ImageItem> images,
            List<CategoryItem> categories,
            List<ProductOption> options,
            String updatedAt,
            String lastUpdate
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ImageItem(
            String url
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CategoryItem(
            Integer id,
            String name
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProductOption(
            String id,
            String ean,
            String name,
            Boolean available,
            List<ImageItem> images,
            List<PricingItem> pricing,
            List<StockItem> stocks,
            String seller
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PricingItem(
            BigDecimal listPrice,
            BigDecimal price
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StockItem(
            Integer value
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CampaignsResponse(
            List<CampaignItem> data,
            Pagination meta
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CampaignItem(
            String id,
            String name,
            String type,
            String offerType,
            String organizationId,
            String status,
            String url,
            String code,
            List<BrandChannel> channels
    ) {
    }

    public record ShortenerRequest(
            String organizationId,
            String type,
            String url,
            String mdasc
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ShortenerResponse(
            String shortUrl,
            String originalUrl,
            String urlCode
    ) {
    }
}
