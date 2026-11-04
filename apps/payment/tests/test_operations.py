"""Тесты сценариев платежей: идемпотентность, компенсации, сверка и гонка возвратов."""

import uuid
from copy import deepcopy
from datetime import timedelta

import pytest

from payment import clock, errors, operations


def make_in_memory_deps(provider_overrides=None, now_ref=None):
    payments = {}
    txs = {}
    outbox = []
    current_time = now_ref if now_ref is not None else [clock.utcnow()]

    def now_fn():
        return current_time[0]

    def by_key(key):
        for tx in txs.values():
            if tx["idempotency_key"] == key:
                return {"payment": deepcopy(payments[tx["payment_id"]]), "transaction": deepcopy(tx)}
        return None

    def start_authorization(order_id, customer_id, amount, key, corr_id):
        known = by_key(key)
        if known:
            return known
        for p in payments.values():
            if p["order_id"] == order_id and p["status"] not in ("DECLINED", "VOIDED"):
                raise errors.conflict("по заказу уже есть действующий платёж", {"orderId": order_id})
        pid = str(uuid.uuid4())
        pay = {
            "id": pid,
            "order_id": order_id,
            "customer_id": customer_id,
            "amount": amount,
            "refunded_amount": 0,
            "status": "PENDING",
            "provider_payment_id": None,
            "authorized_at": None,
            "captured_at": None,
            "version": 1,
        }
        payments[pid] = pay
        tid = str(uuid.uuid4())
        tx = {
            "id": tid,
            "payment_id": pid,
            "type": "AUTHORIZE",
            "amount": amount,
            "status": "PENDING",
            "idempotency_key": key,
            "request": {"amount": amount, "correlationId": corr_id},
            "outcome": None,
            "provider_ref": None,
            "error_code": None,
            "created_at": now_fn(),
            "finished_at": None,
        }
        txs[tid] = tx
        return {"payment": deepcopy(pay), "transaction": deepcopy(tx)}

    def start_operation(order_id, key, corr_id, plan_fn):
        known = by_key(key)
        if known:
            return known
        order_pays = [p for p in payments.values() if p["order_id"] == order_id]
        if not order_pays:
            return {"payment": None, "transaction": None}
        pay = deepcopy(order_pays[-1])
        planned = plan_fn(pay)
        if planned is None:
            return {"payment": pay, "transaction": None}
        tid = str(uuid.uuid4())
        tx = {
            "id": tid,
            "payment_id": pay["id"],
            "type": planned["type"],
            "amount": planned["amount"],
            "status": "PENDING",
            "idempotency_key": key,
            "request": {"amount": planned["amount"], "correlationId": corr_id},
            "outcome": None,
            "provider_ref": None,
            "error_code": None,
            "created_at": now_fn(),
            "finished_at": None,
        }
        txs[tid] = tx
        return {"payment": pay, "transaction": deepcopy(tx)}

    def finish_transaction(tx_id, complete_fn):
        tx = txs[tx_id]
        if tx["status"] != "PENDING":
            return deepcopy(tx)
        pay = deepcopy(payments[tx["payment_id"]])
        completion = complete_fn(pay, deepcopy(tx))
        pay["version"] += 1
        payments[pay["id"]] = pay
        tx["status"] = completion["status"]
        tx["outcome"] = completion["outcome"]
        tx["provider_ref"] = completion.get("provider_ref")
        tx["error_code"] = completion.get("error_code")
        tx["finished_at"] = now_fn()
        outbox.extend(completion.get("events") or [])
        return deepcopy(tx)

    def open_operations(order_id):
        order_pays = [p for p in payments.values() if p["order_id"] == order_id]
        if not order_pays:
            return None
        pay = order_pays[-1]
        pending = [
            deepcopy(t)
            for t in txs.values()
            if t["payment_id"] == pay["id"] and t["status"] == "PENDING"
        ]
        return {"payment": deepcopy(pay), "transactions": pending}

    def history_of_order(order_id):
        ps = [deepcopy(p) for p in payments.values() if p["order_id"] == order_id]
        pids = {p["id"] for p in ps}
        ts = [deepcopy(t) for t in txs.values() if t["payment_id"] in pids]
        return {"payments": ps, "transactions": ts}

    provider_calls = []
    prov = {
        "hold": lambda oid, amt, cur, key: (
            provider_calls.append(("hold", key)) or {"provider_payment_id": f"yk-{oid[:8]}", "held": True}
        ),
        "capture": lambda pid, amt, key: provider_calls.append(("capture", key)),
        "cancel": lambda pid, key: provider_calls.append(("cancel", key)),
        "refund": lambda pid, amt, key: (
            provider_calls.append(("refund", key)) or {"refund_id": f"ref-{key}"}
        ),
        "status": lambda pid: {"status": "succeeded", "refunded_amount": 0},
    }
    if provider_overrides:
        prov.update(provider_overrides)

    deps = {
        "in_flight_ms": 5_000,
        "now": now_fn,
        "store": {
            "start_authorization": start_authorization,
            "start_operation": start_operation,
            "finish_transaction": finish_transaction,
            "open_operations": open_operations,
            "pending_operations": lambda *_args: [],
            "history_of_order": history_of_order,
        },
        "provider": prov,
    }
    return deps, {
        "payments": payments,
        "txs": txs,
        "outbox": outbox,
        "calls": provider_calls,
        "now": current_time,
    }


def test_authorize_idempotent_and_conflict_on_wrong_amount():
    deps, state = make_in_memory_deps()
    oid, cid = str(uuid.uuid4()), str(uuid.uuid4())
    req = {"orderId": oid, "customerId": cid, "amount": 50_000, "currency": "RUB", "idempotencyKey": "k1"}

    r1 = operations.authorize(deps, req)
    r2 = operations.authorize(deps, req)
    assert r1 == r2
    assert r1["status"] == "AUTHORIZED"
    assert len(state["calls"]) == 1
    assert len(state["outbox"]) == 1
    assert state["outbox"][0]["eventType"] == "PaymentAuthorized"

    with pytest.raises(Exception) as exc:
        operations.authorize(deps, {**req, "amount": 60_000})
    assert errors.app_info(exc.value)["status"] == 409


def test_bank_decline_returns_declined_and_publishes_failed():
    declined = {
        "provider_payment_id": "yk-dec",
        "held": False,
        "decline_reason": "insufficient_funds",
    }
    deps, state = make_in_memory_deps({"hold": lambda oid, amt, cur, key: declined})
    oid, cid = str(uuid.uuid4()), str(uuid.uuid4())
    res = operations.authorize(
        deps,
        {"orderId": oid, "customerId": cid, "amount": 90_000, "currency": "RUB", "idempotencyKey": "k-dec"},
    )
    assert res["status"] == "DECLINED"
    assert res["declineReason"] == "insufficient_funds"
    assert state["outbox"][0]["eventType"] == "PaymentFailed"


def test_void_without_payment_returns_voided_false():
    deps, _ = make_in_memory_deps()
    res = operations.void(deps, {"orderId": str(uuid.uuid4()), "idempotencyKey": "v1"})
    assert res == {"paymentId": None, "voided": False}


def test_two_abandoned_refunds_do_not_double_count_single_provider_refund():
    """Регрессия фикса a856ae3: два брошенных возврата, у провайдера прошёл только один."""
    now_ref = [clock.utcnow()]
    fail_refund = [True]

    def refund_fn(pid, amt, key):
        if fail_refund[0]:
            raise errors.external("потерян ответ")
        return {"refund_id": f"ref-{key}"}

    deps, state = make_in_memory_deps(
        {
            "refund": refund_fn,
            "status": lambda _pid: {"status": "succeeded", "refunded_amount": 30_000},
        },
        now_ref=now_ref,
    )
    oid, cid = str(uuid.uuid4()), str(uuid.uuid4())
    operations.authorize(
        deps,
        {"orderId": oid, "customerId": cid, "amount": 100_000, "currency": "RUB", "idempotencyKey": "a1"},
    )
    operations.capture(deps, {"orderId": oid, "idempotencyKey": "c1"})

    # Первый возврат упал с 502 (остался PENDING)
    with pytest.raises(Exception) as exc:
        operations.refund(deps, {"orderId": oid, "idempotencyKey": "r1", "amount": 30_000})
    assert errors.app_info(exc.value)["status"] == 502

    # Вручную имитируем второй брошенный PENDING возврат с той же суммой
    pay_id = next(iter(state["payments"]))
    tx2_id = str(uuid.uuid4())
    state["txs"][tx2_id] = {
        "id": tx2_id,
        "payment_id": pay_id,
        "type": "REFUND",
        "amount": 30_000,
        "status": "PENDING",
        "idempotency_key": "r2",
        "request": {"amount": 30_000, "correlationId": "corr"},
        "outcome": None,
        "provider_ref": None,
        "error_code": None,
        "created_at": now_ref[0],
        "finished_at": None,
    }

    # Прошло > 5 сек; запускаем третий возврат — предыдущие должны свериться честно
    now_ref[0] = now_ref[0] + timedelta(seconds=10)
    fail_refund[0] = False
    res = operations.refund(deps, {"orderId": oid, "idempotencyKey": "r3", "amount": 20_000})
    assert res["status"] == "PARTIALLY_REFUNDED"
    assert res["refundedTotal"] == 50_000
    assert state["payments"][pay_id]["refunded_amount"] == 50_000
    assert state["txs"][tx2_id]["status"] == "FAILED"
    assert state["txs"][tx2_id]["error_code"] == "SUPERSEDED"
