package com.ecommerce.catalogo.controller.dto;

import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Payload de oferta da Shopee Brasil curada manualmente com link gerado em
 * Oferta > Link personalizado no portal affiliate.shopee.com.br.
 * Campos não verificados na página do produto devem permanecer nulos.
 */
public record ShopeeAffiliateOfferRequest(
        @NotBlank(message = "productUrl é obrigatório (URL oficial shopee.com.br)")
        @Size(max = 500, message = "productUrl deve ter no máximo 500 caracteres")
        String productUrl,

        @Size(max = 500, message = "affiliateUrl deve ter no máximo 500 caracteres")
        String affiliateUrl,

        @Size(max = 64, message = "externalId deve ter no máximo 64 caracteres")
        String externalId,

        @NotBlank(message = "title é obrigatório")
        @Size(max = 260, message = "title deve ter no máximo 260 caracteres")
        String title,

        @NotNull(message = "currentPrice é obrigatório")
        @DecimalMin(value = "0.01", message = "currentPrice deve ser maior que zero")
        BigDecimal currentPrice,

        @DecimalMin(value = "0.01", message = "originalPrice deve ser maior que zero")
        BigDecimal originalPrice,

        @Size(max = 500, message = "imageUrl deve ter no máximo 500 caracteres")
        String imageUrl,

        @Size(max = 80, message = "category deve ter no máximo 80 caracteres")
        String category,

        Boolean inStock,

        @Min(value = 0, message = "availableQuantity não pode ser negativo")
        Integer availableQuantity,

        Boolean freeShipping,

        @DecimalMin(value = "0.00", message = "minShippingCost não pode ser negativo")
        BigDecimal minShippingCost,

        @Size(max = 40, message = "fulfillmentType deve ter no máximo 40 caracteres")
        String fulfillmentType,

        @Size(max = 64, message = "sellerId deve ter no máximo 64 caracteres")
        String sellerId,

        @Size(max = 120, message = "sellerName deve ter no máximo 120 caracteres")
        String sellerName,

        Boolean officialStore,

        @DecimalMin(value = "0.0", message = "rating mínimo é 0.0")
        @DecimalMax(value = "5.0", message = "rating máximo é 5.0")
        BigDecimal rating,

        @Min(value = 0, message = "reviewsCount não pode ser negativo")
        Integer reviewsCount,

        @Min(value = 0, message = "soldCount não pode ser negativo")
        Integer soldCount,

        Instant collectedAt,

        Instant expiresAt,

        @Size(max = 60, message = "couponCode deve ter no máximo 60 caracteres")
        String couponCode,

        @Size(max = 255, message = "couponDescription deve ter no máximo 255 caracteres")
        String couponDescription,

        @DecimalMin(value = "0.01", message = "couponDiscountValue deve ser maior que zero")
        BigDecimal couponDiscountValue,

        @Size(max = 20, message = "couponDiscountType deve ter no máximo 20 caracteres")
        String couponDiscountType,

        Instant couponValidUntil,

        Boolean sendToFilter,

        @Size(max = 40, message = "campaignTag deve ter no máximo 40 caracteres")
        String campaignTag,

        @Size(max = 40, message = "sellerReputation deve ter no máximo 40 caracteres")
        String sellerReputation
) {
    public ShopeeAffiliateOfferRequest(
            String productUrl,
            String affiliateUrl,
            String externalId,
            String title,
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            String imageUrl,
            String category,
            Boolean inStock,
            Integer availableQuantity,
            Boolean freeShipping,
            BigDecimal minShippingCost,
            String fulfillmentType,
            String sellerId,
            String sellerName,
            Boolean officialStore,
            BigDecimal rating,
            Integer reviewsCount,
            Integer soldCount,
            Instant collectedAt,
            Instant expiresAt,
            String couponCode,
            String couponDescription,
            BigDecimal couponDiscountValue,
            String couponDiscountType,
            Instant couponValidUntil,
            Boolean sendToFilter
    ) {
        this(
                productUrl, affiliateUrl, externalId, title, currentPrice, originalPrice, imageUrl, category,
                inStock, availableQuantity, freeShipping, minShippingCost, fulfillmentType,
                sellerId, sellerName, officialStore, rating, reviewsCount, soldCount,
                collectedAt, expiresAt, couponCode, couponDescription, couponDiscountValue,
                couponDiscountType, couponValidUntil, sendToFilter, null, null
        );
    }
}
