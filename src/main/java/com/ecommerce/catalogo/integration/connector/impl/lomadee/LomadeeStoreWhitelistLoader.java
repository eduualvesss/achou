package com.ecommerce.catalogo.integration.connector.impl.lomadee;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import com.ecommerce.catalogo.integration.exception.ConnectorConfigurationException;
import com.ecommerce.catalogo.integration.model.RetailerId;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Carrega a whitelist configurável de lojas Lomadee a partir de arquivo externo
 * (LOMADEE_WHITELIST_PATH) ou do classpath (lomadee-stores.json).
 */
@Component
public class LomadeeStoreWhitelistLoader {

    private static final String CLASSPATH_FILE = "lomadee-stores.json";

    private final IntegrationProperties properties;
    private final ObjectMapper objectMapper;

    public LomadeeStoreWhitelistLoader(IntegrationProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public List<LomadeeStoreEntry> loadAll() {
        String customPath = properties.getLomadee().getWhitelistPath();
        try {
            LomadeeStoreEntry[] entries;
            if (customPath != null && !customPath.isBlank()) {
                Path path = Path.of(customPath.trim());
                try (InputStream in = Files.newInputStream(path)) {
                    entries = objectMapper.readValue(in, LomadeeStoreEntry[].class);
                }
            } else {
                try (InputStream in = new ClassPathResource(CLASSPATH_FILE).getInputStream()) {
                    entries = objectMapper.readValue(in, LomadeeStoreEntry[].class);
                }
            }
            return entries == null ? List.of() : Arrays.asList(entries);
        } catch (Exception ex) {
            throw new ConnectorConfigurationException(RetailerId.LOMADEE,
                    "Falha ao carregar whitelist Lomadee: " + ex.getMessage());
        }
    }

    public List<LomadeeStoreEntry> loadEnabledProductStores() {
        return loadAll().stream()
                .filter(LomadeeStoreEntry::enabled)
                .filter(entry -> isValidUuid(entry.organizationId()))
                .toList();
    }

    public static boolean isValidUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            UUID.fromString(raw.trim());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LomadeeStoreEntry(
            String slug,
            String displayName,
            String organizationId,
            String defaultCategory,
            boolean enabled,
            boolean campaignsEnabled,
            String catalogStatus
    ) {
    }
}
