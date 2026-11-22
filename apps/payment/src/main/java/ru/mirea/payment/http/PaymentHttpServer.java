package ru.mirea.payment.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.mirea.payment.app.CorrelationContext;
import ru.mirea.payment.app.JsonCodec;
import ru.mirea.payment.app.PaymentOperationsService;
import ru.mirea.payment.app.StructuredLogger;
import ru.mirea.payment.error.AppException;
import ru.mirea.payment.error.UnauthorizedException;
import ru.mirea.payment.error.ValidationException;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** HTTP-сервер внутреннего API платежей (на стандартном JDK HttpServer). */
public final class PaymentHttpServer implements AutoCloseable {
    private static final String SERVICE = "payment";
    private static final Pattern ORDER_HISTORY_RE = Pattern.compile("^/payments/orders/([^/]+)$");

    private final HttpServer server;
    private final PaymentOperationsService service;
    private final String internalToken;
    private final Supplier<Map<String, Object>> readinessCheck;
    private final long startedNano = System.nanoTime();
    private final StructuredLogger logger = new StructuredLogger("http");
    private final ConcurrentHashMap<String, double[]> metrics = new ConcurrentHashMap<>();

    public PaymentHttpServer(
            int port,
            PaymentOperationsService service,
            String internalToken,
            Supplier<Map<String, Object>> readinessCheck
    ) throws IOException {
        this.service = service;
        this.internalToken = internalToken;
        this.readinessCheck = readinessCheck;
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        this.server.setExecutor(Executors.newFixedThreadPool(16));
        this.server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        long started = System.nanoTime();
        String method = exchange.getRequestMethod().toUpperCase();
        String path = exchange.getRequestURI().getPath();
        String corrId = CorrelationContext.accept(exchange.getRequestHeaders().getFirst("X-Correlation-Id"));

        Response res = CorrelationContext.runWith(corrId, () -> {
            try {
                return dispatch(method, path, exchange);
            } catch (AppException ex) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("code", ex.code());
                err.put("message", ex.getMessage());
                err.put("details", ex.details());
                err.put("correlationId", corrId);
                return Response.json(ex.status(), err, path);
            } catch (Exception ex) {
                logger.error("необработанная ошибка запроса", Map.of(
                        "method", method,
                        "path", path,
                        "error", String.valueOf(ex.getMessage())
                ));
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("code", "INTERNAL_ERROR");
                err.put("message", "внутренняя ошибка сервиса платежей");
                err.put("correlationId", corrId);
                return Response.json(500, err, path);
            }
        });

        double elapsedSec = (System.nanoTime() - started) / 1_000_000_000.0;
        recordMetric(method, res.routeLabel(), res.status(), elapsedSec);
        if (!"/health".equals(path) && !"/ready".equals(path) && !"/metrics".equals(path)) {
            logger.info("http запрос", Map.of(
                    "method", method,
                    "route", res.routeLabel(),
                    "status", res.status(),
                    "ms", Math.round(elapsedSec * 1000.0)
            ));
        }

        byte[] bytes = res.payload().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", res.contentType());
        exchange.getResponseHeaders().set("X-Correlation-Id", corrId);
        exchange.sendResponseHeaders(res.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Response dispatch(String method, String path, HttpExchange exchange) throws IOException {
        if ("GET".equals(method) && "/health".equals(path)) {
            long uptimeSec = (System.nanoTime() - startedNano) / 1_000_000_000L;
            return Response.json(200, Map.of("status", "ok", "service", SERVICE, "uptimeSec", uptimeSec), "/health");
        }
        if ("GET".equals(method) && "/ready".equals(path)) {
            Map<String, Object> dbCheck = readinessCheck.get();
            Map<String, Object> checks = Map.of("database", dbCheck);
            boolean ok = "ok".equals(dbCheck.get("status"));
            int code = ok ? 200 : 503;
            return Response.json(code, Map.of("status", ok ? "ready" : "not_ready", "service", SERVICE, "checks", checks), "/ready");
        }
        if ("GET".equals(method) && "/metrics".equals(path)) {
            return new Response(200, "text/plain; version=0.0.4; charset=utf-8", renderMetrics(), "/metrics");
        }

        if ("POST".equals(method) && "/payments/authorize".equals(path)) {
            verifyInternalToken(exchange);
            return Response.json(200, service.authorize(readJson(exchange)), path);
        }
        if ("POST".equals(method) && "/payments/capture".equals(path)) {
            verifyInternalToken(exchange);
            return Response.json(200, service.capture(readJson(exchange)), path);
        }
        if ("POST".equals(method) && "/payments/void".equals(path)) {
            verifyInternalToken(exchange);
            return Response.json(200, service.voidPayment(readJson(exchange)), path);
        }
        if ("POST".equals(method) && "/payments/refund".equals(path)) {
            verifyInternalToken(exchange);
            return Response.json(200, service.refund(readJson(exchange)), path);
        }

        Matcher m = ORDER_HISTORY_RE.matcher(path);
        if ("GET".equals(method) && m.matches()) {
            verifyInternalToken(exchange);
            return Response.json(200, service.historyOfOrder(m.group(1)), "/payments/orders/:orderId");
        }

        return Response.json(404, Map.of("code", "NOT_FOUND", "message", "маршрут не найден"), path);
    }

    private void verifyInternalToken(HttpExchange exchange) {
        String provided = exchange.getRequestHeaders().getFirst("x-internal-token");
        if (provided == null || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                internalToken.getBytes(StandardCharsets.UTF_8)
        )) {
            throw new UnauthorizedException("требуется служебный токен доступа");
        }
    }

    private static Map<String, Object> readJson(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (raw.length == 0) {
            return Map.of();
        }
        try {
            return JsonCodec.parseMap(new String(raw, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException ex) {
            throw new ValidationException("тело запроса должно быть корректным JSON");
        }
    }

    private void recordMetric(String method, String route, int status, double seconds) {
        String key = method + "|" + route + "|" + status;
        metrics.compute(key, (k, v) -> {
            if (v == null) {
                return new double[]{1.0, seconds};
            }
            v[0] += 1.0;
            v[1] += seconds;
            return v;
        });
    }

    private String renderMetrics() {
        StringBuilder sb = new StringBuilder();
        sb.append("# HELP http_requests_total Число обработанных запросов.\n");
        sb.append("# TYPE http_requests_total counter\n");
        metrics.forEach((key, val) -> {
            String[] parts = key.split("\\|", 3);
            sb.append(String.format("http_requests_total{service=\"%s\",method=\"%s\",route=\"%s\",status=\"%s\"} %.0f%n",
                    SERVICE, parts[0], parts[1], parts[2], val[0]));
        });
        return sb.toString();
    }

    private record Response(int status, String contentType, String payload, String routeLabel) {
        static Response json(int status, Object body, String routeLabel) {
            return new Response(status, "application/json; charset=utf-8", JsonCodec.stringify(body), routeLabel);
        }
    }
}
