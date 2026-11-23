package ru.mirea.payment;

import org.junit.jupiter.api.Test;
import ru.mirea.payment.app.JsonCodec;
import ru.mirea.payment.app.PaymentOperationsService;
import ru.mirea.payment.http.PaymentHttpServer;
import ru.mirea.payment.port.HoldRequest;
import ru.mirea.payment.port.HoldResult;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaymentHttpApiTest {

    @Test
    void authGuardAndFullHttpLifecycle() throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-06T12:00:00Z"));
        PaymentOperationsTest.InMemoryPaymentRepo repo = new PaymentOperationsTest.InMemoryPaymentRepo(now);
        PaymentProvider provider = new PaymentProvider() {
            @Override public HoldResult hold(HoldRequest req) { return new HoldResult("yk-http", true, null); }
            @Override public void capture(String id, long amt, String key) {}
            @Override public void cancel(String id, String key) {}
            @Override public String refund(String id, long amt, String key) { return "ref-http"; }
            @Override public ProviderPaymentStatus status(String id) { return new ProviderPaymentStatus("succeeded", 0); }
        };
        PaymentOperationsService svc = new PaymentOperationsService(
                repo, provider, 5_000, PaymentOperationsTest.mutableClock(now)
        );
        try (PaymentHttpServer server = new PaymentHttpServer(0, svc, "secret-tok", repo::readiness)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            HttpClient client = HttpClient.newHttpClient();

            HttpResponse<String> health = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, health.statusCode());

            HttpResponse<String> unauth = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/payments/authorize"))
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauth.statusCode());

            String oid = UUID.randomUUID().toString();
            String cid = UUID.randomUUID().toString();
            HttpResponse<String> auth = post(client, base + "/payments/authorize", "secret-tok", Map.of(
                    "orderId", oid, "customerId", cid, "amount", 100_000, "currency", "RUB", "idempotencyKey", "a1"
            ));
            assertEquals(200, auth.statusCode());
            assertEquals("AUTHORIZED", JsonCodec.parseMap(auth.body()).get("status"));

            HttpResponse<String> cap = post(client, base + "/payments/capture", "secret-tok", Map.of(
                    "orderId", oid, "idempotencyKey", "c1"
            ));
            assertEquals(200, cap.statusCode());
            assertEquals("CAPTURED", JsonCodec.parseMap(cap.body()).get("status"));

            HttpResponse<String> badVoid = post(client, base + "/payments/void", "secret-tok", Map.of(
                    "orderId", oid, "idempotencyKey", "v1"
            ));
            assertEquals(422, badVoid.statusCode());

            HttpResponse<String> ref = post(client, base + "/payments/refund", "secret-tok", Map.of(
                    "orderId", oid, "idempotencyKey", "r1", "amount", 40_000
            ));
            assertEquals(200, ref.statusCode());
            assertEquals("PARTIALLY_REFUNDED", JsonCodec.parseMap(ref.body()).get("status"));

            HttpResponse<String> hist = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/payments/orders/" + oid))
                            .header("x-internal-token", "secret-tok")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, hist.statusCode());
            Map<String, Object> parsed = JsonCodec.parseMap(hist.body());
            assertEquals(oid, parsed.get("orderId"));
            assertEquals(3, ((List<?>) parsed.get("transactions")).size());
        }
    }

    private static HttpResponse<String> post(HttpClient client, String url, String token, Map<String, Object> body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .header("x-internal-token", token)
                        .POST(HttpRequest.BodyPublishers.ofString(JsonCodec.stringify(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }
}
