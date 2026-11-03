"""
Сценарии платёжных операций и денежной истории заказа (PAY-1..4, PAY-6).

Процедурная реализация: зависимости передаются словарём `deps`
(`store`, `provider`, `in_flight_ms`, `now`).
"""

import re

from . import clock, domain, errors, events, money
from .context import correlation, get_correlation_id

MAX_KEY_LENGTH = 100
UUID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
    re.IGNORECASE,
)


def is_uuid(value):
    return isinstance(value, str) and bool(UUID_RE.match(value))


def _validate_command(command):
    if not isinstance(command, dict) or not is_uuid(command.get("orderId")):
        raise errors.validation("orderId: нужен идентификатор заказа")
    key = command.get("idempotencyKey")
    if not isinstance(key, str) or key.strip() == "" or len(key) > MAX_KEY_LENGTH:
        raise errors.validation(f"idempotencyKey: нужна строка до {MAX_KEY_LENGTH} символов")


def _ensure_same_operation(started, op_type, order_id, amount=None):
    tx = started["transaction"]
    payment = started["payment"]
    if (
        tx["type"] != op_type
        or payment["order_id"] != order_id
        or (amount is not None and tx["amount"] != amount)
    ):
        raise errors.conflict(
            "ключ идемпотентности уже использован для другой операции",
            {"idempotencyKey": tx["idempotency_key"]},
        )


def _replay(tx):
    outcome = tx.get("outcome")
    if not outcome:
        raise errors.conflict(
            "операция с этим ключом ещё выполняется — повторите позже",
            {"idempotencyKey": tx["idempotency_key"]},
        )
    if "rejected" in outcome:
        raise errors.domain_rule(outcome["rejected"], {"operation": tx["type"]})
    return outcome["result"]


def _happened(tx, payment, provider_status):
    op_type = tx["type"]
    if op_type == "CAPTURE":
        return provider_status["status"] == "succeeded"
    if op_type == "VOID":
        return provider_status["status"] == "canceled"
    if op_type == "REFUND":
        return provider_status["refunded_amount"] >= payment["refunded_amount"] + tx["amount"]
    return False


def _success(result, event_list, provider_ref=None):
    return {
        "status": "SUCCEEDED",
        "outcome": {"result": result},
        "provider_ref": provider_ref,
        "error_code": None,
        "events": event_list,
    }


def _succeed(deps, tx, provider_ref=None, provider_status=None):
    now_fn = deps.get("now") or clock.utcnow

    def complete(current, _tx_row):
        at = now_fn()
        if provider_status is not None and not _happened(tx, current, provider_status):
            raise errors.not_at_provider()
        op_type = tx["type"]
        if op_type == "CAPTURE":
            domain.mark_captured(current, at)
            return _success(
                {"paymentId": current["id"], "status": "CAPTURED", "amount": tx["amount"]},
                [events.captured(current, at)],
            )
        if op_type == "VOID":
            domain.mark_voided(current)
            return _success(
                {"paymentId": current["id"], "voided": True},
                [events.voided(current, at)],
            )
        if op_type == "REFUND":
            domain.mark_refunded(current, tx["amount"])
            return _success(
                {
                    "paymentId": current["id"],
                    "status": current["status"],
                    "refundedTotal": current["refunded_amount"],
                },
                [events.refunded(current, tx["amount"], at)],
                provider_ref=provider_ref,
            )
        raise errors.domain_rule("итог холда фиксируется только по ответу провайдера")

    return deps["store"]["finish_transaction"](tx["id"], complete)


def _reject(deps, tx, rejected_info):
    now_fn = deps.get("now") or clock.utcnow

    def complete(current, _tx_row):
        at = now_fn()
        return {
            "status": "FAILED",
            "error_code": rejected_info["code"],
            "provider_ref": None,
            "outcome": {"rejected": f"провайдер отклонил операцию: {rejected_info['message']}"},
            "events": [events.failed(current, tx["type"], rejected_info["message"], at)],
        }

    return deps["store"]["finish_transaction"](tx["id"], complete)


def _drive(deps, started):
    payment = started["payment"]
    tx = started["transaction"]
    key = tx["idempotency_key"]
    provider_id = payment["provider_payment_id"] or ""
    amount = tx["amount"]
    prov = deps["provider"]
    now_fn = deps.get("now") or clock.utcnow

    if tx["type"] == "AUTHORIZE":
        hold_result = prov["hold"](payment["order_id"], amount, "RUB", key)

        def complete(current, _tx_row):
            at = now_fn()
            if hold_result["held"]:
                domain.mark_authorized(current, hold_result["provider_payment_id"], at)
                return _success(
                    {"paymentId": current["id"], "status": "AUTHORIZED"},
                    [events.authorized(current, at)],
                    provider_ref=hold_result["provider_payment_id"],
                )
            reason = hold_result.get("decline_reason") or "банк отклонил операцию"
            domain.mark_declined(current, hold_result.get("provider_payment_id"))
            return {
                "status": "FAILED",
                "error_code": "DECLINED",
                "provider_ref": hold_result.get("provider_payment_id"),
                "outcome": {
                    "result": {
                        "paymentId": current["id"],
                        "status": "DECLINED",
                        "declineReason": reason,
                    }
                },
                "events": [events.failed(current, "AUTHORIZE", reason, at)],
            }

        return deps["store"]["finish_transaction"](tx["id"], complete)

    if tx["type"] == "CAPTURE":
        prov["capture"](provider_id, amount, key)
        return _succeed(deps, tx)

    if tx["type"] == "VOID":
        prov["cancel"](provider_id, key)
        return _succeed(deps, tx)

    if tx["type"] == "REFUND":
        res = prov["refund"](provider_id, amount, key)
        return _succeed(deps, tx, provider_ref=res["refund_id"])

    raise errors.domain_rule(f"неизвестный тип операции: {tx['type']}")


def _settle(deps, started):
    if started["transaction"]["status"] != "PENDING":
        return _replay(started["transaction"])
    try:
        finished = _drive(deps, started)
    except Exception as exc:
        rejected_info = errors.provider_rejected_info(exc)
        if rejected_info is None:
            raise
        finished = _reject(deps, started["transaction"], rejected_info)
    return _replay(finished)


def _status_of(deps, payment):
    provider_id = payment["provider_payment_id"]
    if not provider_id:
        raise errors.external("состояние платежа у провайдера неизвестно", {"paymentId": payment["id"]})
    return deps["provider"]["status"](provider_id)


def _close_if_happened(deps, tx, provider_status):
    try:
        _succeed(deps, tx, provider_status=provider_status)
        return True
    except Exception as exc:
        if errors.is_not_at_provider(exc):
            return False
        raise


def _close_superseded(deps, payment, stale):
    closable = [t for t in stale if t["type"] != "AUTHORIZE"]
    if not closable:
        return
    now_dt = (deps.get("now") or clock.utcnow)()
    in_flight_ms = deps.get("in_flight_ms", 5_000)
    for t in closable:
        age_ms = (now_dt - t["created_at"]).total_seconds() * 1000.0
        if age_ms < in_flight_ms:
            raise errors.external(
                "предыдущая операция по платежу ещё выполняется — повторите",
                {"paymentId": payment["id"]},
            )
    provider_status = _status_of(deps, payment)
    for tx in closable:
        if not _close_if_happened(deps, tx, provider_status):
            deps["store"]["finish_transaction"](
                tx["id"],
                lambda _p, _t: {
                    "status": "FAILED",
                    "error_code": "SUPERSEDED",
                    "provider_ref": None,
                    "outcome": {
                        "rejected": "операция не выполнена провайдером и заменена более новой"
                    },
                    "events": [],
                },
            )


def _start_next(deps, command, plan_fn):
    opened = deps["store"]["open_operations"](command["orderId"])
    if opened:
        stale = [t for t in opened["transactions"] if t["idempotency_key"] != command["idempotencyKey"]]
        if stale:
            _close_superseded(deps, opened["payment"], stale)
    return deps["store"]["start_operation"](
        command["orderId"],
        command["idempotencyKey"],
        get_correlation_id(),
        plan_fn,
    )


def authorize(deps, request):
    _validate_command(request)
    if not is_uuid(request.get("customerId")):
        raise errors.validation("customerId: нужен идентификатор клиента")
    if request.get("currency") != "RUB":
        raise errors.validation("currency: поддерживаются только рубли")
    money.assert_amount(request.get("amount"))
    started = deps["store"]["start_authorization"](
        request["orderId"],
        request["customerId"],
        request["amount"],
        request["idempotencyKey"],
        get_correlation_id(),
    )
    _ensure_same_operation(started, "AUTHORIZE", request["orderId"], request["amount"])
    return _settle(deps, started)


def capture(deps, request):
    _validate_command(request)
    started = _start_next(deps, request, domain.plan_capture)
    if not started["transaction"]:
        raise errors.domain_rule("по заказу нет платежа для списания")
    _ensure_same_operation(started, "CAPTURE", request["orderId"])
    return _settle(deps, started)


def void(deps, request):
    _validate_command(request)
    started = _start_next(deps, request, domain.plan_void)
    if not started["transaction"]:
        return {"paymentId": started["payment"]["id"] if started["payment"] else None, "voided": False}
    _ensure_same_operation(started, "VOID", request["orderId"])
    return _settle(deps, started)


def refund(deps, request):
    _validate_command(request)
    money.assert_amount(request.get("amount"))
    amount = request["amount"]
    started = _start_next(deps, request, lambda p: domain.plan_refund(p, amount))
    if not started["transaction"]:
        raise errors.domain_rule("по заказу нет платежа для возврата")
    _ensure_same_operation(started, "REFUND", request["orderId"], amount)
    return _settle(deps, started)


def reconcile_operation(deps, started):
    tx = started["transaction"]
    corr = (tx.get("request") or {}).get("correlationId") or ""
    with correlation(corr):
        if tx["type"] == "AUTHORIZE":
            try:
                _settle(deps, started)
            except Exception as exc:
                info = errors.app_info(exc)
                if info is None or info["status"] != 422:
                    raise
            return True
        provider_status = _status_of(deps, started["payment"])
        return _close_if_happened(deps, tx, provider_status)


def history_of_order(deps, order_id):
    if not is_uuid(order_id):
        raise errors.validation("orderId: нужен идентификатор заказа")
    data = deps["store"]["history_of_order"](order_id)
    return {
        "orderId": order_id,
        "payments": [
            {
                "id": p["id"],
                "status": p["status"],
                "amount": p["amount"],
                "refundedAmount": p["refunded_amount"],
                "authorizedAt": clock.iso(p["authorized_at"]),
                "capturedAt": clock.iso(p["captured_at"]),
            }
            for p in data["payments"]
        ],
        "transactions": [
            {
                "id": t["id"],
                "paymentId": t["payment_id"],
                "type": t["type"],
                "amount": t["amount"],
                "status": t["status"],
                "idempotencyKey": t["idempotency_key"],
                "errorCode": t["error_code"],
                "createdAt": clock.iso(t["created_at"]),
                "finishedAt": clock.iso(t["finished_at"]),
            }
            for t in data["transactions"]
        ],
    }
