package com.ecommerce.catalogo.integration.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class IntegrationHttpConfig {

    private static final Logger log = LoggerFactory.getLogger(IntegrationHttpConfig.class);

    @Bean
    public Clock systemClock() {
        return Clock.systemUTC();
    }

    @Bean
    @Primary
    public RestClient.Builder integrationRestClientBuilder(IntegrationProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getResilience().getConnectTimeoutMs());
        factory.setReadTimeout(properties.getResilience().getReadTimeoutMs());
        return RestClient.builder().requestFactory(factory);
    }

    @Bean("filterApiRestClientBuilder")
    public RestClient.Builder filterApiRestClientBuilder(IntegrationProperties properties) {
        HttpClient.Builder httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getFilterApi().getConnectTimeoutMs()));
        SSLContext extraTrust = buildCombinedSslContext();
        if (extraTrust != null) {
            httpClient.sslContext(extraTrust);
        }
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient.build());
        factory.setReadTimeout(Duration.ofMillis(properties.getFilterApi().getReadTimeoutMs()));
        return RestClient.builder().requestFactory(factory);
    }

    @Bean(destroyMethod = "shutdown")
    public ExecutorService connectorSearchExecutor() {
        return Executors.newFixedThreadPool(16);
    }

    private static SSLContext buildCombinedSslContext() {
        List<String> candidates = List.of(
                System.getenv("NODE_EXTRA_CA_CERTS") != null ? System.getenv("NODE_EXTRA_CA_CERTS") : "",
                System.getenv("SSL_CERT_FILE") != null ? System.getenv("SSL_CERT_FILE") : "",
                "/etc/ssl/certs/ca-certificates.crt"
        );
        try {
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);

            // Preserve JVM default CAs so public endpoints keep working as well.
            TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            defaultTmf.init((KeyStore) null);
            int idx = 0;
            for (var tm : defaultTmf.getTrustManagers()) {
                if (tm instanceof javax.net.ssl.X509TrustManager x509) {
                    for (var cert : x509.getAcceptedIssuers()) {
                        trustStore.setCertificateEntry("jvm-" + (idx++), cert);
                    }
                }
            }

            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            int extraCount = 0;
            for (String candidate : candidates) {
                if (candidate == null || candidate.isBlank()) {
                    continue;
                }
                Path path = Path.of(candidate);
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                try (InputStream in = Files.newInputStream(path)) {
                    for (Certificate cert : cf.generateCertificates(in)) {
                        trustStore.setCertificateEntry("extra-" + (extraCount++), cert);
                    }
                } catch (Exception ex) {
                    log.debug("Ignorando bundle CA {}: {}", candidate, ex.getMessage());
                }
            }

            if (extraCount == 0) {
                return null;
            }
            TrustManagerFactory combinedTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            combinedTmf.init(trustStore);
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, combinedTmf.getTrustManagers(), null);
            log.info("Truststore combinado carregado para API de Filtros ({} CAs extras).", extraCount);
            return sslContext;
        } catch (Exception ex) {
            log.warn("Falha ao construir truststore combinado para API de Filtros: {}", ex.getMessage());
            return null;
        }
    }
}

