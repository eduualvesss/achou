package com.ecommerce.catalogo.integration.connector.impl.lomadee;

import com.ecommerce.catalogo.integration.config.IntegrationProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.LongConsumer;

/**
 * Rate limiter com janela deslizante de 60 segundos para a API da Lomadee:
 * - Limite global de 60 requisições/minuto por API key
 * - Limite dedicado de 10 requisições/minuto para GET /affiliate/products
 * - Respeita headers X-RateLimit-Remaining / X-RateLimit-Reset quando informados
 */
@Component
public class LomadeeRateLimiter {

    private static final long WINDOW_MS = 60_000L;

    private final IntegrationProperties properties;
    private final Clock clock;
    private final LongConsumer sleeper;
    private final Deque<Long> globalTimestamps = new ArrayDeque<>();
    private final Deque<Long> productTimestamps = new ArrayDeque<>();
    private volatile long serverBlockedUntilMs = 0L;

    @Autowired
    public LomadeeRateLimiter(IntegrationProperties properties, Clock clock) {
        this(properties, clock, millis -> {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Thread interrompida durante rate limit da Lomadee", e);
            }
        });
    }

    public LomadeeRateLimiter(IntegrationProperties properties, Clock clock, LongConsumer sleeper) {
        this.properties = properties;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    public void acquire(boolean productsEndpoint) {
        int globalLimit = Math.max(1, properties.getLomadee().getMaxGlobalRequestsPerMinute());
        int productLimit = Math.max(1, Math.min(globalLimit, properties.getLomadee().getMaxProductRequestsPerMinute()));

        while (true) {
            long waitMs;
            synchronized (this) {
                long now = clock.millis();
                long serverWait = serverBlockedUntilMs > now ? (serverBlockedUntilMs - now) : 0L;
                prune(globalTimestamps, now);
                prune(productTimestamps, now);

                long globalWait = waitForWindow(globalTimestamps, globalLimit, now);
                long productWait = productsEndpoint ? waitForWindow(productTimestamps, productLimit, now) : 0L;

                waitMs = Math.max(serverWait, Math.max(globalWait, productWait));
                if (waitMs <= 0L) {
                    globalTimestamps.addLast(now);
                    if (productsEndpoint) {
                        productTimestamps.addLast(now);
                    }
                    return;
                }
            }
            sleeper.accept(waitMs);
        }
    }

    public void updateFromHeaders(HttpHeaders headers) {
        if (headers == null) {
            return;
        }
        String remainingRaw = headers.getFirst("X-RateLimit-Remaining");
        String resetRaw = headers.getFirst("X-RateLimit-Reset");
        if (remainingRaw == null || resetRaw == null) {
            return;
        }
        try {
            int remaining = Integer.parseInt(remainingRaw.trim());
            long resetEpochSec = Long.parseLong(resetRaw.trim());
            if (remaining <= 0 && resetEpochSec > 0) {
                long resetMs = resetEpochSec * 1000L;
                long now = clock.millis();
                if (resetMs > now) {
                    serverBlockedUntilMs = Math.min(now + WINDOW_MS, resetMs);
                }
            }
        } catch (NumberFormatException ignored) {
            // Ignora headers não numéricos
        }
    }

    private void prune(Deque<Long> window, long now) {
        long cutoff = now - WINDOW_MS;
        while (!window.isEmpty() && window.peekFirst() <= cutoff) {
            window.pollFirst();
        }
    }

    private long waitForWindow(Deque<Long> window, int maxRequests, long now) {
        if (window.size() < maxRequests || window.isEmpty()) {
            return 0L;
        }
        long oldest = window.peekFirst();
        long unlockAt = oldest + WINDOW_MS + 1L;
        return Math.max(1L, unlockAt - now);
    }
}
