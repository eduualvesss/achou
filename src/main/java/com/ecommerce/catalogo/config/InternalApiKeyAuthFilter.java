package com.ecommerce.catalogo.config;

import com.ecommerce.catalogo.exception.ErroResposta;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;

/**
 * Filtro HTTP que propaga X-Correlation-Id e valida X-Internal-Api-Key em tempo constante
 * para endpoints internos/administrativos quando uma chave estiver configurada ou exigida.
 */
@Component
public class InternalApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String HEADER_API_KEY = "X-Internal-Api-Key";
    public static final String HEADER_CORRELATION_ID = "X-Correlation-Id";

    private static final List<String> PROTECTED_PREFIXES = List.of(
            "/produtos", "/estoque", "/promocoes", "/catalogos", "/ofertas", "/lojas"
    );

    private final ObjectMapper objectMapper;
    private final String expectedKey;
    private final boolean requireKey;

    public InternalApiKeyAuthFilter(
            ObjectMapper objectMapper,
            @Value("${internal.auth.api-key:}") String expectedKey,
            @Value("${internal.auth.require-key:false}") boolean requireKey
    ) {
        this.objectMapper = objectMapper;
        this.expectedKey = expectedKey == null ? "" : expectedKey.trim();
        this.requireKey = requireKey;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String correlationId = request.getHeader(HEADER_CORRELATION_ID);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = UUID.randomUUID().toString();
        }
        MDC.put("correlationId", correlationId);
        response.setHeader(HEADER_CORRELATION_ID, correlationId);

        try {
            if (requiresAuth(request.getRequestURI())) {
                if (expectedKey.isBlank()) {
                    if (requireKey) {
                        writeError(request, response, HttpStatus.SERVICE_UNAVAILABLE,
                                "Autenticação interna indisponível: chave não configurada");
                        return;
                    }
                } else {
                    String providedKey = request.getHeader(HEADER_API_KEY);
                    if (providedKey == null || !constantTimeEquals(expectedKey, providedKey)) {
                        writeError(request, response, HttpStatus.UNAUTHORIZED,
                                "Header X-Internal-Api-Key ausente ou inválido");
                        return;
                    }
                }
            }
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove("correlationId");
        }
    }

    private boolean requiresAuth(String uri) {
        if (uri == null) {
            return false;
        }
        for (String prefix : PROTECTED_PREFIXES) {
            if (uri.equals(prefix) || uri.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean constantTimeEquals(String expected, String provided) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8)
        );
    }

    private void writeError(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            String mensagem
    ) throws IOException {
        ErroResposta body = ErroResposta.of(
                status.value(),
                status.getReasonPhrase(),
                mensagem,
                request.getRequestURI(),
                List.of()
        );
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), body);
    }
}
