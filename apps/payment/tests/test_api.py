"""Тесты WSGI HTTP API сервиса платежей: авторизация токеном, маршруты, коды ответов."""

import io
import json
import uuid

from payment import api
from tests.test_operations import make_in_memory_deps


def _wsgi_call(app, method, path, body=None, token=None):
    raw = json.dumps(body).encode("utf-8") if body is not None else b""
    environ = {
        "REQUEST_METHOD": method,
        "PATH_INFO": path,
        "CONTENT_LENGTH": str(len(raw)),
        "wsgi.input": io.BytesIO(raw),
    }
    if token is not None:
        environ["HTTP_X_INTERNAL_TOKEN"] = token
    captured = {}

    def start_response(status, headers):
        captured["status"] = int(status.split(" ", 1)[0])
        captured["headers"] = dict(headers)

    chunks = app(environ, start_response)
    text = b"".join(chunks).decode("utf-8")
    parsed = json.loads(text) if captured["headers"]["Content-Type"].startswith("application/json") else text
    return captured["status"], parsed


def test_internal_token_guard_and_health_routes():
    deps, _ = make_in_memory_deps()
    app = api.make_app(deps, "secret-token", readiness_fn=lambda: {"status": "ok", "ms": 1})

    status, body = _wsgi_call(app, "GET", "/health")
    assert status == 200 and body["service"] == "payment"

    status, body = _wsgi_call(app, "GET", "/ready")
    assert status == 200 and body["status"] == "ready"

    status, _ = _wsgi_call(app, "POST", "/payments/authorize", body={})
    assert status == 401

    status, _ = _wsgi_call(app, "POST", "/payments/authorize", body={}, token="wrong")
    assert status == 401


def test_full_http_payment_flow_and_history():
    deps, _ = make_in_memory_deps()
    app = api.make_app(deps, "tok", readiness_fn=lambda: {"status": "ok", "ms": 1})
    oid, cid = str(uuid.uuid4()), str(uuid.uuid4())

    st, body = _wsgi_call(
        app,
        "POST",
        "/payments/authorize",
        {"orderId": oid, "customerId": cid, "amount": 100_000, "currency": "RUB", "idempotencyKey": "a1"},
        token="tok",
    )
    assert st == 200 and body["status"] == "AUTHORIZED"

    st, body = _wsgi_call(
        app,
        "POST",
        "/payments/capture",
        {"orderId": oid, "idempotencyKey": "c1"},
        token="tok",
    )
    assert st == 200 and body["status"] == "CAPTURED"

    st, _ = _wsgi_call(
        app,
        "POST",
        "/payments/void",
        {"orderId": oid, "idempotencyKey": "v1"},
        token="tok",
    )
    assert st == 422

    st, body = _wsgi_call(
        app,
        "POST",
        "/payments/refund",
        {"orderId": oid, "idempotencyKey": "r1", "amount": 40_000},
        token="tok",
    )
    assert st == 200 and body["status"] == "PARTIALLY_REFUNDED" and body["refundedTotal"] == 40_000

    st, hist = _wsgi_call(app, "GET", f"/payments/orders/{oid}", token="tok")
    assert st == 200
    assert hist["orderId"] == oid
    assert len(hist["payments"]) == 1
    assert len(hist["transactions"]) == 3
