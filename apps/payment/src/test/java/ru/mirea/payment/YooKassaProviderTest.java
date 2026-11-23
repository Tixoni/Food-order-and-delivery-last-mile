package ru.mirea.payment;

import org.junit.jupiter.api.Test;
import ru.mirea.payment.error.CircuitOpenException;
import ru.mirea.payment.error.ExternalServiceException;
import ru.mirea.payment.error.ProviderRejectedException;
import ru.mirea.payment.infra.CircuitBreaker;
import ru.mirea.payment.infra.YooKassaProvider;
import ru.mirea.payment.port.HoldRequest;
import ru.mirea.payment.port.HoldResult;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YooKassaProviderTest {

    @Test
    void circuitBreakerOpensAndRecovers() {
        AtomicLong clock = new AtomicLong(100_000L);
        AtomicInteger calls = new AtomicInteger();
        YooKassaProvider provider = new YooKassaProvider(
                "http://provider.local", "shop", "secret", 500, 1, 1, 5, 3, 10_000,
                (method, url, headers, body, timeout) -> {
                    if (calls.incrementAndGet() <= 3) {
                        return new YooKassaProvider.RawResponse(500, "{\"description\":\"err\"}");
                    }
                    return new YooKassaProvider.RawResponse(200, "{\"id\":\"yk-ok\",\"status\":\"waiting_for_capture\"}");
                },
                ms -> {},
                clock::get
        );

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            assertThrows(ExternalServiceException.class, () ->
                    provider.hold(new HoldRequest("ord-1", 10_000, "RUB", "k-" + idx)));
        }
        assertEquals(CircuitBreaker.State.OPEN, provider.circuitState());
        assertThrows(CircuitOpenException.class, () ->
                provider.hold(new HoldRequest("ord-1", 10_000, "RUB", "k-fast")));
        assertEquals(3, calls.get());

        clock.addAndGet(10_500L);
        HoldResult ok = provider.hold(new HoldRequest("ord-1", 10_000, "RUB", "k-rec"));
        assertTrue(ok.held());
        assertEquals(CircuitBreaker.State.CLOSED, provider.circuitState());
    }

    @Test
    void fourXxBusinessErrorDoesNotOpenBreaker() {
        YooKassaProvider provider = new YooKassaProvider(
                "http://provider.local", "shop", "secret", 500, 2, 1, 5, 3, 10_000,
                (m, u, h, b, t) -> new YooKassaProvider.RawResponse(400, "{\"code\":\"invalid_request\",\"description\":\"already canceled\"}"),
                ms -> {},
                System::currentTimeMillis
        );
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            assertThrows(ProviderRejectedException.class, () -> provider.cancel("yk-1", "k-" + idx));
        }
        assertEquals(CircuitBreaker.State.CLOSED, provider.circuitState());
    }
}
