package ru.mirea.payment.infra;

import ru.mirea.payment.app.JsonCodec;
import ru.mirea.payment.app.StructuredLogger;
import ru.mirea.payment.domain.Money;
import ru.mirea.payment.error.AppException;
import ru.mirea.payment.error.CircuitOpenException;
import ru.mirea.payment.error.ExternalServiceException;
import ru.mirea.payment.error.ProviderRejectedException;
import ru.mirea.payment.error.TimeoutAppException;
import ru.mirea.payment.port.HoldRequest;
import ru.mirea.payment.port.HoldResult;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Адаптер провайдера с контрактом ЮKassa API v3 (Anti-Corruption Layer). */
public final class YooKassaProvider implements PaymentProvider {

    @FunctionalInterface
    public interface HttpTransport {
        RawResponse send(String method, String url, Map<String, String> headers, String body, Duration timeout);
    }

    public record RawResponse(int statusCode, String body) {}

    private final String baseUrl;
    private final String authorization;
    private final long timeoutMs;
    private final int retryAttempts;
    private final long retryBaseDelayMs;
    private final long retryMaxDelayMs;
    private final CircuitBreaker breaker;
    private final HttpTransport transport;
    private final LongConsumer sleeper;
    private final StructuredLogger logger = new StructuredLogger("provider");

    public YooKassaProvider(
            String baseUrl,
            String shopId,
            String secretKey,
            long timeoutMs,
            int retryAttempts,
            long retryBaseDelayMs,
            long retryMaxDelayMs,
            int breakerThreshold,
            long breakerOpenMs
    ) {
        this(
                baseUrl, shopId, secretKey, timeoutMs,
                retryAttempts, retryBaseDelayMs, retryMaxDelayMs,
                breakerThreshold, breakerOpenMs,
                defaultTransport(), YooKassaProvider::defaultSleep, System::currentTimeMillis
        );
    }

    public YooKassaProvider(
            String baseUrl,
            String shopId,
            String secretKey,
            long timeoutMs,
            int retryAttempts,
            long retryBaseDelayMs,
            long retryMaxDelayMs,
            int breakerThreshold,
            long breakerOpenMs,
            HttpTransport transport,
            LongConsumer sleeper,
            LongSupplier clockMs
    ) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String rawCreds = shopId + ":" + secretKey;
        this.authorization = "Basic " + Base64.getEncoder().encodeToString(rawCreds.getBytes(StandardCharsets.UTF_8));
        this.timeoutMs = timeoutMs;
        this.retryAttempts = Math.max(1, retryAttempts);
        this.retryBaseDelayMs = retryBaseDelayMs;
        this.retryMaxDelayMs = retryMaxDelayMs;
        this.breaker = new CircuitBreaker("payment-provider", breakerThreshold, breakerOpenMs, clockMs);
        this.transport = transport;
        this.sleeper = sleeper;
    }

    public CircuitBreaker.State circuitState() {
        return breaker.currentState();
    }

    @Override
    public HoldResult hold(HoldRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", Map.of("value", Money.of(request.amount()).toProviderValue(), "currency", request.currency()));
        body.put("capture", false);
        body.put("description", "Заказ " + request.orderId());
        body.put("metadata", Map.of("orderId", request.orderId()));

        Map<String, Object> resp = call("hold", "/v3/payments", request.idempotencyKey(), body);
        String status = asString(resp.get("status"));
        String id = asString(resp.get("id"));
        if ("waiting_for_capture".equals(status)) {
            return new HoldResult(id, true, null);
        }
        if ("canceled".equals(status)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) resp.get("cancellation_details");
            String reason = details != null ? asString(details.get("reason")) : null;
            return new HoldResult(id, false, reason != null ? reason : "declined");
        }
        throw new ExternalServiceException("провайдер вернул незавершённый холд", Map.of("status", String.valueOf(status)));
    }

    @Override
    public void capture(String providerPaymentId, long amount, String idempotencyKey) {
        String encoded = URLEncoder.encode(providerPaymentId, StandardCharsets.UTF_8);
        call("capture", "/v3/payments/" + encoded + "/capture", idempotencyKey,
                Map.of("amount", Map.of("value", Money.of(amount).toProviderValue(), "currency", "RUB")));
    }

    @Override
    public void cancel(String providerPaymentId, String idempotencyKey) {
        String encoded = URLEncoder.encode(providerPaymentId, StandardCharsets.UTF_8);
        call("cancel", "/v3/payments/" + encoded + "/cancel", idempotencyKey, Map.of());
    }

    @Override
    public String refund(String providerPaymentId, long amount, String idempotencyKey) {
        Map<String, Object> resp = call("refund", "/v3/refunds", idempotencyKey, Map.of(
                "payment_id", providerPaymentId,
                "amount", Map.of("value", Money.of(amount).toProviderValue(), "currency", "RUB")
        ));
        return asString(resp.get("id"));
    }

    @Override
    public ProviderPaymentStatus status(String providerPaymentId) {
        String encoded = URLEncoder.encode(providerPaymentId, StandardCharsets.UTF_8);
        Map<String, Object> resp = call("status", "/v3/payments/" + encoded, null, null);
        String status = asString(resp.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> refunded = (Map<String, Object>) resp.get("refunded_amount");
        long refundedKopecks = refunded != null && refunded.get("value") != null
                ? Money.fromProviderValue(String.valueOf(refunded.get("value")))
                : 0L;
        return new ProviderPaymentStatus(status, refundedKopecks);
    }

    private Map<String, Object> call(String operation, String path, String key, Map<String, Object> body) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= retryAttempts; attempt++) {
            try {
                return breaker.execute(() -> sendOnce(operation, path, key, body));
            } catch (RuntimeException ex) {
                last = ex;
                boolean retryable = ex instanceof AppException app
                        && app.isDependencyFailure()
                        && !(ex instanceof CircuitOpenException);
                if (attempt >= retryAttempts || !retryable) {
                    throw ex;
                }
                long base = Math.min(retryMaxDelayMs, retryBaseDelayMs * (1L << (attempt - 1)));
                long delay = Math.max(1L, (long) (ThreadLocalRandom.current().nextDouble(0.5, 1.0) * base));
                logger.debug("повтор вызова провайдера", Map.of("operation", operation, "attempt", attempt));
                sleeper.accept(delay);
            }
        }
        throw last;
    }

    private Map<String, Object> sendOnce(String operation, String path, String key, Map<String, Object> body) {
        long started = System.nanoTime();
        String method = key == null ? "GET" : "POST";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", authorization);
        String jsonBody = null;
        if (key != null) {
            headers.put("Idempotence-Key", key);
            headers.put("Content-Type", "application/json");
            jsonBody = JsonCodec.stringify(body);
        }

        RawResponse resp = transport.send(method, baseUrl + path, headers, jsonBody, Duration.ofMillis(timeoutMs));
        long ms = (System.nanoTime() - started) / 1_000_000L;
        logger.info("ответ провайдера", Map.of("operation", operation, "status", resp.statusCode(), "ms", ms));

        Map<String, Object> payload;
        try {
            payload = JsonCodec.parseMap(resp.body());
        } catch (IllegalArgumentException ignored) {
            payload = Map.of();
        }

        if (resp.statusCode() >= 500) {
            throw new ExternalServiceException(
                    "платёжный провайдер ответил ошибкой",
                    Map.of("operation", operation, "status", resp.statusCode())
            );
        }
        if (resp.statusCode() == 401 || resp.statusCode() == 403) {
            logger.error("провайдер не принял учётные данные магазина", Map.of("operation", operation));
            throw new ExternalServiceException("платёжный провайдер отклонил учётные данные", Map.of("operation", operation));
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String desc = asString(payload.get("description"));
            String code = asString(payload.get("code"));
            throw new ProviderRejectedException(
                    desc != null ? desc : "операция отклонена",
                    code != null ? code : "invalid_request"
            );
        }
        return payload;
    }

    private static HttpTransport defaultTransport() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        return (method, url, headers, body, timeout) -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(timeout);
            headers.forEach(builder::header);
            if ("GET".equals(method)) {
                builder.GET();
            } else {
                builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
            }
            try {
                HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new RawResponse(response.statusCode(), response.body());
            } catch (HttpTimeoutException ex) {
                throw new TimeoutAppException("платёжный провайдер не ответил вовремя", Map.of("url", url));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ExternalServiceException("вызов провайдера прерван", Map.of());
            } catch (Exception ex) {
                throw new ExternalServiceException("платёжный провайдер недоступен", Map.of("reason", ex.getMessage() == null ? "io" : ex.getMessage()));
            }
        };
    }

    private static void defaultSleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }
}
