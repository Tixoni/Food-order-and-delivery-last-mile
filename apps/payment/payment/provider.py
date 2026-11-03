"""
Адаптер платёжного провайдера с контрактом ЮKassa API v3 (Anti-Corruption Layer).

Все рубли строкой, HTTP-статусы провайдера и размыкатель цепи изолированы здесь.
В журнал не попадают ни тела запросов, ни тела ответов провайдера (SEC-3).
"""

import base64
import json
import socket
import time
import urllib.error
import urllib.parse
import urllib.request

from . import breaker, errors, log, money


def create_provider(provider_config, http_call=None, sleep_fn=None, now_fn=None):
    creds = f"{provider_config['shop_id']}:{provider_config['secret_key']}".encode()
    auth_header = "Basic " + base64.b64encode(creds).decode("ascii")
    cb = breaker.new_breaker(
        "payment-provider",
        failure_threshold=provider_config["breaker"]["failure_threshold"],
        open_duration_ms=provider_config["breaker"]["open_duration_ms"],
        now_fn=now_fn,
    )
    return {
        "config": provider_config,
        "auth_header": auth_header,
        "breaker": cb,
        "http_call": http_call or _default_http_call,
        "sleep": sleep_fn or time.sleep,
    }


def _default_http_call(method, url, headers, body_bytes, timeout_sec):
    req = urllib.request.Request(url, data=body_bytes, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read()
    except TimeoutError as exc:
        raise errors.timeout("платёжный провайдер не ответил вовремя") from exc
    except urllib.error.URLError as exc:
        if isinstance(exc.reason, TimeoutError | socket.timeout):
            raise errors.timeout("платёжный провайдер не ответил вовремя") from exc
        raise errors.external("платёжный провайдер недоступен") from exc
    except OSError as exc:
        raise errors.external("платёжный провайдер недоступен") from exc


def _send(prov, operation, path, idempotency_key, body):
    cfg = prov["config"]
    url = f"{cfg['url']}{path}"
    method = "GET" if idempotency_key is None else "POST"
    headers = {"Authorization": prov["auth_header"]}
    body_bytes = None
    if idempotency_key is not None:
        headers["Idempotence-Key"] = idempotency_key
        headers["Content-Type"] = "application/json"
        body_bytes = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    started = time.monotonic()
    try:
        status_code, raw = prov["http_call"](method, url, headers, body_bytes, cfg["timeout_ms"] / 1000.0)
    except Exception as exc:
        info = errors.app_info(exc)
        if info is not None:
            log.warn("провайдер не ответил", component="provider", operation=operation, status=info["status"])
            raise
        log.warn("провайдер не ответил", component="provider", operation=operation)
        raise errors.external("платёжный провайдер недоступен", {"operation": operation}) from exc

    try:
        payload = json.loads(raw.decode("utf-8")) if raw else {}
    except (UnicodeDecodeError, json.JSONDecodeError):
        payload = {}

    log.info(
        "ответ провайдера",
        component="provider",
        operation=operation,
        status=status_code,
        ms=round((time.monotonic() - started) * 1000),
    )

    if status_code >= 500:
        raise errors.external(
            "платёжный провайдер ответил ошибкой",
            {"operation": operation, "status": status_code},
        )
    if status_code in (401, 403):
        log.error("провайдер не принял учётные данные магазина", component="provider", operation=operation)
        raise errors.external("платёжный провайдер отклонил учётные данные", {"operation": operation})
    if status_code < 200 or status_code >= 300:
        raise errors.provider_rejected(
            payload.get("description") or "операция отклонена",
            payload.get("code") or "invalid_request",
        )
    return payload


def _call(prov, operation, path, idempotency_key, body):
    retry_cfg = prov["config"]["retry"]

    def once():
        return breaker.execute_with_breaker(
            prov["breaker"],
            lambda: _send(prov, operation, path, idempotency_key, body),
        )

    return breaker.retry_call(
        once,
        attempts=retry_cfg["attempts"],
        base_delay_ms=retry_cfg["base_delay_ms"],
        max_delay_ms=retry_cfg["max_delay_ms"],
        sleep_fn=prov["sleep"],
    )


def hold(prov, order_id, amount, currency, idempotency_key):
    body = _call(
        prov,
        "hold",
        "/v3/payments",
        idempotency_key,
        {
            "amount": {"value": money.to_provider_value(amount), "currency": currency},
            "capture": False,
            "description": f"Заказ {order_id}",
            "metadata": {"orderId": order_id},
        },
    )
    status = body.get("status")
    if status == "waiting_for_capture":
        return {"provider_payment_id": body["id"], "held": True, "decline_reason": None}
    if status == "canceled":
        details = body.get("cancellation_details") or {}
        return {
            "provider_payment_id": body.get("id"),
            "held": False,
            "decline_reason": details.get("reason") or "declined",
        }
    raise errors.external("провайдер вернул незавершённый холд", {"status": status})


def capture(prov, provider_payment_id, amount, idempotency_key):
    quoted = urllib.parse.quote(provider_payment_id, safe="")
    _call(
        prov,
        "capture",
        f"/v3/payments/{quoted}/capture",
        idempotency_key,
        {"amount": {"value": money.to_provider_value(amount), "currency": "RUB"}},
    )


def cancel(prov, provider_payment_id, idempotency_key):
    quoted = urllib.parse.quote(provider_payment_id, safe="")
    _call(prov, "cancel", f"/v3/payments/{quoted}/cancel", idempotency_key, {})


def refund(prov, provider_payment_id, amount, idempotency_key):
    body = _call(
        prov,
        "refund",
        "/v3/refunds",
        idempotency_key,
        {
            "payment_id": provider_payment_id,
            "amount": {"value": money.to_provider_value(amount), "currency": "RUB"},
        },
    )
    return {"refund_id": body["id"]}


def status(prov, provider_payment_id):
    quoted = urllib.parse.quote(provider_payment_id, safe="")
    body = _call(prov, "status", f"/v3/payments/{quoted}", None, None)
    refunded_obj = body.get("refunded_amount")
    refunded_kopecks = money.from_provider_value(refunded_obj["value"]) if refunded_obj else 0
    return {"status": body["status"], "refunded_amount": refunded_kopecks}
