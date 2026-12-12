package com.ecommerce.catalogo.controller.dto;

import jakarta.validation.constraints.*;

import java.math.BigDecimal;

/**
 * Payload de oferta da Amazon Brasil curada via SiteStripe pelo associado,
 * sem scraping automatizado — utilizando ASIN/URL oficial da Amazon e tag de associado.
 */
public record AmazonSiteStripeOfferRequest(
        @NotBlank(message = "productUrlOrAsin é obrigatório (ASIN B0... ou URL amazon.com.br / amzn.to)")
        @Size(max = 500, message = "productUrlOrAsin deve ter no máximo 500 caracteres")
        String productUrlOrAsin,

        @Size(max = 500, message = "affiliateUrl deve ter no máximo 500 caracteres")
        String affiliateUrl,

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

        Boolean freeShipping,
        Boolean officialStore,

        @DecimalMin(value = "0.0", message = "rating mínimo é 0.0")
        @DecimalMax(value = "5.0", message = "rating máximo é 5.0")
        BigDecimal rating,

        @Min(value = 0, message = "reviewsCount não pode ser negativo")
        Integer reviewsCount,

        Boolean sendToFilter,

        @Size(max = 60, message = "couponCode deve ter no máximo 60 caracteres")
        String couponCode,

        @Size(max = 255, message = "couponDescription deve ter no máximo 255 caracteres")
        String couponDescription,

        @DecimalMin(value = "0.01", message = "couponDiscountValue deve ser maior que zero")
        BigDecimal couponDiscountValue,

        @Size(max = 20, message = "couponDiscountType deve ter no máximo 20 caracteres")
        String couponDiscountType,

        @Size(max = 40, message = "campaignTag deve ter no máximo 40 caracteres")
        String campaignTag
) {
    public AmazonSiteStripeOfferRequest(
            String productUrlOrAsin,
            String affiliateUrl,
            String title,
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            String imageUrl,
            String category,
            Boolean freeShipping,
            Boolean officialStore,
            BigDecimal rating,
            Integer reviewsCount,
            Boolean sendToFilter
    ) {
        this(productUrlOrAsin, affiliateUrl, title, currentPrice, originalPrice, imageUrl, category,
                freeShipping, officialStore, rating, reviewsCount, sendToFilter,
                null, null, null, null, null);
    }

    public AmazonSiteStripeOfferRequest(
            String productUrlOrAsin,
            String affiliateUrl,
            String title,
            BigDecimal currentPrice,
            BigDecimal originalPrice,
            String imageUrl,
            String category,
            Boolean freeShipping,
            Boolean officialStore,
            BigDecimal rating,
            Integer reviewsCount,
            Boolean sendToFilter,
            String couponCode,
            String couponDescription,
            BigDecimal couponDiscountValue,
            String couponDiscountType
    ) {
        this(productUrlOrAsin, affiliateUrl, title, currentPrice, originalPrice, imageUrl, category,
                freeShipping, officialStore, rating, reviewsCount, sendToFilter,
                couponCode, couponDescription, couponDiscountValue, couponDiscountType, null);
    }
}
