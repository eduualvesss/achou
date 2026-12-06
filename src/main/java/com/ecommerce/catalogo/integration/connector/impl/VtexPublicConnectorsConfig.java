package com.ecommerce.catalogo.integration.connector.impl;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.connector.RetailerConnector;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.ecommerce.catalogo.integration.resilience.ConnectorResilienceExecutor;
import com.ecommerce.catalogo.integration.service.OfferDeduplicator;
import com.ecommerce.catalogo.integration.service.PriceAndCurrencyNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.time.Clock;

/**
 * Registra os conectores públicos em tempo real das 7 lojas oficiais VTEX
 * (Samsung, Motorola, Acer, Electrolux, Polishop, Oster e Philco).
 */
@Configuration
public class VtexPublicConnectorsConfig {

    @Bean
    public RetailerConnector samsungConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.SAMSUNG, props.getRetailers().getSamsung(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }

    @Bean
    public RetailerConnector motorolaConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.MOTOROLA, props.getRetailers().getMotorola(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }

    @Bean
    public RetailerConnector acerConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.ACER, props.getRetailers().getAcer(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }

    @Bean
    public RetailerConnector electroluxConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.ELECTROLUX, props.getRetailers().getElectrolux(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }

    @Bean
    public RetailerConnector polishopConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.POLISHOP, props.getRetailers().getPolishop(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }

    @Bean
    public RetailerConnector osterConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.OSTER, props.getRetailers().getOster(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }

    @Bean
    public RetailerConnector philcoConnector(
            IntegrationProperties props, ConnectorResilienceExecutor resilience,
            PriceAndCurrencyNormalizer normalizer, OfferDeduplicator deduplicator,
            Clock clock, RestClient.Builder builder, ObjectMapper mapper) {
        return new VtexPublicRetailerConnector(
                RetailerId.PHILCO, props.getRetailers().getPhilco(),
                props, resilience, normalizer, deduplicator, clock, builder.build(), mapper);
    }
}
