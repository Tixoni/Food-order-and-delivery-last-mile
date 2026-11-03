"""
HTTP API сервиса платежей — WSGI-приложение (функция без классов).

Внутренний API защищён служебным токеном `x-internal-token`:
    POST /payments/authorize
    POST /payments/capture
    POST /payments/void
    POST /payments/refund
    GET  /payments/orders/{orderId}
Открытые служебные маршруты:
    GET  /health, GET /ready, GET /metrics
"""

import hmac
import json
import re
import threading
import time
import traceback

from . import db, errors, log, operations
from .context import accept_correlation_id, correlation

SERVICE = "payment"
STARTED = time.monotonic()

STATUS_TEXT = {
    200: "OK",
    400: "Bad Request",
    401: "Unauthorized",
    404: "Not Found",
    405: "Method Not Allowed",
    409: "Conflict",
    422: "Unprocessable Entity",
    500: "Internal Server Error",
    502: "Bad Gateway",
    503: "Service Unavailable",
    504: "Gateway Timeout",
}

ORDER_HISTORY_RE = re.compile(r"^/payments/orders/([^/]+)$")


def _encode_json(body):
    return json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _read_json_body(environ):
    raw_len = environ.get("CONTENT_LENGTH") or "0"
    try:
        length = int(raw_len)
    except ValueError as exc:
        raise errors.validation("неверный Content-Length") from exc
    if length <= 0:
        return {}
    raw = environ["wsgi.input"].read(length)
    if not raw:
        return {}
    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise errors.validation("тело запроса должно быть корректным JSON") from exc
    return parsed if isinstance(parsed, dict) else {}


def _check_internal_token(environ, expected_token):
    provided = environ.get("HTTP_X_INTERNAL_TOKEN") or ""
    if not provided or not hmac.compare_digest(provided, expected_token):
        raise errors.unauthorized("требуется служебный токен доступа")


def make_app(deps, internal_token, readiness_fn=None):
    readiness_fn = readiness_fn or db.readiness
    metrics = {}
    metrics_lock = threading.Lock()

    def record_metric(method, route, status_code, elapsed):
        with metrics_lock:
            key = (method, route, status_code)
            count, total = metrics.get(key, (0, 0.0))
            metrics[key] = (count + 1, total + elapsed)

    def render_metrics():
        lines = [
            "# HELP http_requests_total Число обработанных запросов.",
            "# TYPE http_requests_total counter",
        ]
        with metrics_lock:
            snap = dict(metrics)
        for (method, route, code), (count, _) in sorted(snap.items()):
            labels = f'service="{SERVICE}",method="{method}",route="{route}",status="{code}"'
            lines.append(f"http_requests_total{{{labels}}} {count}")
        lines += [
            "# HELP http_request_duration_seconds Время обработки запросов.",
            "# TYPE http_request_duration_seconds summary",
        ]
        for (method, route, code), (count, total) in sorted(snap.items()):
            labels = f'service="{SERVICE}",method="{method}",route="{route}",status="{code}"'
            lines.append(f"http_request_duration_seconds_sum{{{labels}}} {total:.6f}")
            lines.append(f"http_request_duration_seconds_count{{{labels}}} {count}")
        return "\n".join(lines) + "\n"

    def dispatch(method, path, environ):
        if method == "GET" and path == "/health":
            body = {"status": "ok", "service": SERVICE, "uptimeSec": round(time.monotonic() - STARTED)}
            return 200, "json", body, "/health"
        if method == "GET" and path == "/ready":
            checks = {"database": readiness_fn()}
            if any(c["status"] == "fail" for c in checks.values()):
                return 503, "json", {"status": "not_ready", "service": SERVICE, "checks": checks}, "/ready"
            return 200, "json", {"status": "ready", "service": SERVICE, "checks": checks}, "/ready"
        if method == "GET" and path == "/metrics":
            return 200, "text", render_metrics(), "/metrics"

        if method == "POST" and path == "/payments/authorize":
            _check_internal_token(environ, internal_token)
            return 200, "json", operations.authorize(deps, _read_json_body(environ)), path
        if method == "POST" and path == "/payments/capture":
            _check_internal_token(environ, internal_token)
            return 200, "json", operations.capture(deps, _read_json_body(environ)), path
        if method == "POST" and path == "/payments/void":
            _check_internal_token(environ, internal_token)
            return 200, "json", operations.void(deps, _read_json_body(environ)), path
        if method == "POST" and path == "/payments/refund":
            _check_internal_token(environ, internal_token)
            return 200, "json", operations.refund(deps, _read_json_body(environ)), path

        match = ORDER_HISTORY_RE.match(path)
        if method == "GET" and match:
            _check_internal_token(environ, internal_token)
            return 200, "json", operations.history_of_order(deps, match.group(1)), "/payments/orders/:orderId"

        return 404, "json", {"code": "NOT_FOUND", "message": "маршрут не найден"}, path

    def application(environ, start_response):
        started = time.monotonic()
        method = environ.get("REQUEST_METHOD", "GET").upper()
        path = environ.get("PATH_INFO", "/") or "/"
        corr_id = accept_correlation_id(environ.get("HTTP_X_CORRELATION_ID"))
        route_label = path

        with correlation(corr_id):
            try:
                status_code, kind, body, route_label = dispatch(method, path, environ)
            except Exception as exc:  # noqa: BLE001 — преобразуем любую ошибку в HTTP-ответ
                info = errors.app_info(exc)
                if info is not None:
                    status_code = info["status"]
                    kind = "json"
                    body = {
                        "code": info["code"],
                        "message": info["message"],
                        "details": info["details"],
                        "correlationId": corr_id,
                    }
                else:
                    status_code = 500
                    kind = "json"
                    log.error(
                        "необработанная ошибка запроса",
                        component="http",
                        method=method,
                        path=path,
                        error=str(exc),
                        trace=traceback.format_exc(limit=4),
                    )
                    body = {
                        "code": "INTERNAL_ERROR",
                        "message": "внутренняя ошибка сервиса платежей",
                        "correlationId": corr_id,
                    }

            elapsed = time.monotonic() - started
            record_metric(method, route_label, status_code, elapsed)
            if path not in ("/health", "/ready", "/metrics"):
                log.info(
                    "http запрос",
                    component="http",
                    method=method,
                    route=route_label,
                    status=status_code,
                    ms=round(elapsed * 1000),
                )

            if kind == "text":
                payload = body.encode("utf-8")
                content_type = "text/plain; version=0.0.4; charset=utf-8"
            else:
                payload = _encode_json(body)
                content_type = "application/json; charset=utf-8"

            headers = [
                ("Content-Type", content_type),
                ("Content-Length", str(len(payload))),
                ("X-Correlation-Id", corr_id),
            ]
            start_response(f"{status_code} {STATUS_TEXT.get(status_code, 'Error')}", headers)
            return [payload]

    return application
