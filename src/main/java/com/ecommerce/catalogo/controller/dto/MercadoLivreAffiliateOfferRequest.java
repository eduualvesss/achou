package com.ecommerce.catalogo.controller.dto;

import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Payload de oferta do Mercado Livre Brasil (MLB) curada com link oficial
 * gerado no Gerador de Links (meli.la / mercadolivre.com/sec/) ou com parâmetros
 * validados matt_tool + matt_word da conta de afiliado.
 */
public record MercadoLivreAffiliateOfferRequest(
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

        @Size(max = 500, message = "affiliateUrl deve ter no máximo 500 caracteres")
        String affiliateUrl,

        @Size(max = 500, message = "originalUrl deve ter no máximo 500 caracteres")
        String originalUrl,

        @Size(max = 500, message = "imageUrl deve ter no máximo 500 caracteres")
        String imageUrl,

        @Size(max = 80, message = "category deve ter no máximo 80 caracteres")
        String category,

        @Size(max = 120, message = "sellerName deve ter no máximo 120 caracteres")
        String sellerName,

        Boolean officialStore,

        Boolean freeShipping,

        Boolean fullDelivery,

        @Min(value = 0, message = "availableQuantity não pode ser negativo")
        Integer availableQuantity,

        Boolean inStock,

        @DecimalMin(value = "0.0", message = "averageStars mínimo é 0.0")
        @DecimalMax(value = "5.0", message = "averageStars máximo é 5.0")
        BigDecimal averageStars,

        @Min(value = 0, message = "reviewsCount não pode ser negativo")
        Integer reviewsCount,

        @Min(value = 0, message = "soldCount não pode ser negativo")
        Integer soldCount,

        Boolean sendToFilter
) {
}
