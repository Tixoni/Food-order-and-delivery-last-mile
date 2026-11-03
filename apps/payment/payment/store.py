"""
Хранилище платежей на ручном SQL (payment_db: payments, payment_transactions, outbox_messages).

Транзакция БД никогда не охватывает сетевой вызов к провайдеру: начало и фиксация
итога — две короткие транзакции, вызов провайдера выполняется между ними.
"""

import json

import psycopg

from . import clock, db, errors

UNIQUE_VIOLATION = "23505"


def _to_payment(row):
    return {
        "id": str(row["id"]),
        "order_id": str(row["order_id"]),
        "customer_id": str(row["customer_id"]),
        "amount": int(row["amount"]),
        "refunded_amount": int(row["refunded_amount"]),
        "status": row["status"],
        "provider_payment_id": row["provider_payment_id"],
        "authorized_at": clock.parse_iso(row["authorized_at"]),
        "captured_at": clock.parse_iso(row["captured_at"]),
        "version": int(row["version"]),
    }


def _to_transaction(row):
    req = row["request"]
    if isinstance(req, str):
        req = json.loads(req)
    resp = row["response"]
    if isinstance(resp, str):
        resp = json.loads(resp)
    return {
        "id": str(row["id"]),
        "payment_id": str(row["payment_id"]),
        "type": row["type"],
        "amount": int(row["amount"]),
        "status": row["status"],
        "idempotency_key": row["idempotency_key"],
        "request": req or {"amount": int(row["amount"]), "correlationId": ""},
        "outcome": resp,
        "provider_ref": row["provider_ref"],
        "error_code": row["error_code"],
        "created_at": clock.parse_iso(row["created_at"]),
        "finished_at": clock.parse_iso(row["finished_at"]),
    }


def _by_key(conn, idempotency_key):
    row = db.fetch_one(
        conn,
        """
        SELECT t.*, to_jsonb(p) AS payment
          FROM payment_transactions t
          JOIN payments p ON p.id = t.payment_id
         WHERE t.idempotency_key = %s
        """,
        (idempotency_key,),
    )
    if not row:
        return None
    pay = row["payment"]
    if isinstance(pay, str):
        pay = json.loads(pay)
    return {"payment": _to_payment(pay), "transaction": _to_transaction(row)}


def _insert_transaction(conn, payment_id, op_type, amount, idempotency_key, correlation_id):
    req_json = json.dumps({"amount": amount, "correlationId": correlation_id}, ensure_ascii=False)
    row = db.fetch_one(
        conn,
        """
        INSERT INTO payment_transactions (payment_id, type, amount, idempotency_key, request)
        VALUES (%s, %s, %s, %s, %s::jsonb)
        ON CONFLICT (idempotency_key) DO NOTHING
        RETURNING *
        """,
        (payment_id, op_type, amount, idempotency_key, req_json),
    )
    if row:
        return _to_transaction(row)
    raced = db.fetch_one(
        conn,
        "SELECT * FROM payment_transactions WHERE idempotency_key = %s",
        (idempotency_key,),
    )
    return _to_transaction(raced)


def start_authorization(order_id, customer_id, amount, idempotency_key, correlation_id):
    with db.transaction() as conn:
        known = _by_key(conn, idempotency_key)
        if known:
            return known
        try:
            inserted = db.fetch_one(
                conn,
                """
                INSERT INTO payments (order_id, customer_id, amount, idempotency_key)
                VALUES (%s, %s, %s, %s)
                ON CONFLICT (idempotency_key) DO NOTHING
                RETURNING *
                """,
                (order_id, customer_id, amount, idempotency_key),
            )
        except psycopg.Error as exc:
            if exc.sqlstate == UNIQUE_VIOLATION:
                raise errors.conflict(
                    "по заказу уже есть действующий платёж",
                    {"orderId": order_id},
                ) from exc
            raise

        if inserted is None:
            raced = _by_key(conn, idempotency_key)
            if raced:
                return raced
            raise errors.conflict(
                "операция с этим ключом ещё создаётся — повторите",
                {"idempotencyKey": idempotency_key},
            )

        payment = _to_payment(inserted)
        tx = _insert_transaction(conn, payment["id"], "AUTHORIZE", amount, idempotency_key, correlation_id)
        return {"payment": payment, "transaction": tx}


def start_operation(order_id, idempotency_key, correlation_id, plan_fn):
    with db.transaction() as conn:
        known = _by_key(conn, idempotency_key)
        if known:
            return known
        row = db.fetch_one(
            conn,
            """
            SELECT * FROM payments
             WHERE order_id = %s
             ORDER BY created_at DESC
             LIMIT 1
               FOR UPDATE
            """,
            (order_id,),
        )
        if not row:
            return {"payment": None, "transaction": None}
        payment = _to_payment(row)
        planned = plan_fn(payment)
        if planned is None:
            return {"payment": payment, "transaction": None}
        tx = _insert_transaction(
            conn,
            payment["id"],
            planned["type"],
            planned["amount"],
            idempotency_key,
            correlation_id,
        )
        return {"payment": payment, "transaction": tx}


def _enqueue(conn, event_list, order_id):
    for event in event_list:
        headers = {
            "partitionKey": order_id,
            "correlationId": event["correlationId"],
        }
        db.execute(
            conn,
            """
            INSERT INTO outbox_messages
                (aggregate_type, aggregate_id, event_type, event_version, payload, headers)
            VALUES (%s, %s, %s, %s, %s::jsonb, %s::jsonb)
            """,
            (
                event["aggregateType"],
                event["aggregateId"],
                event["eventType"],
                event["eventVersion"],
                json.dumps(event, ensure_ascii=False, separators=(",", ":")),
                json.dumps(headers, ensure_ascii=False, separators=(",", ":")),
            ),
        )


def finish_transaction(transaction_id, complete_fn):
    with db.transaction() as conn:
        current_row = db.fetch_one(
            conn,
            "SELECT * FROM payment_transactions WHERE id = %s FOR UPDATE",
            (transaction_id,),
        )
        current = _to_transaction(current_row)
        if current["status"] != "PENDING":
            return current

        pay_row = db.fetch_one(
            conn,
            "SELECT * FROM payments WHERE id = %s FOR UPDATE",
            (current["payment_id"],),
        )
        payment = _to_payment(pay_row)
        expected_version = payment["version"]
        completion = complete_fn(payment, current)

        updated = db.fetch_one(
            conn,
            """
            UPDATE payments
               SET status = %s,
                   refunded_amount = %s,
                   provider_payment_id = %s,
                   authorized_at = %s,
                   captured_at = %s,
                   updated_at = now(),
                   version = version + 1
             WHERE id = %s AND version = %s
            RETURNING id
            """,
            (
                payment["status"],
                payment["refunded_amount"],
                payment["provider_payment_id"],
                payment["authorized_at"],
                payment["captured_at"],
                payment["id"],
                expected_version,
            ),
        )
        if updated is None:
            raise errors.conflict(
                "платёж изменён другой операцией — повторите",
                {"paymentId": payment["id"]},
            )

        finished_row = db.fetch_one(
            conn,
            """
            UPDATE payment_transactions
               SET status = %s,
                   response = %s::jsonb,
                   provider_ref = %s,
                   error_code = %s,
                   finished_at = now()
             WHERE id = %s
            RETURNING *
            """,
            (
                completion["status"],
                json.dumps(completion["outcome"], ensure_ascii=False, separators=(",", ":")),
                completion.get("provider_ref"),
                completion.get("error_code"),
                transaction_id,
            ),
        )
        _enqueue(conn, completion.get("events") or [], payment["order_id"])
        return _to_transaction(finished_row)


def open_operations(order_id):
    with db.connection() as conn:
        row = db.fetch_one(
            conn,
            "SELECT * FROM payments WHERE order_id = %s ORDER BY created_at DESC LIMIT 1",
            (order_id,),
        )
        if not row:
            return None
        tx_rows = db.fetch_all(
            conn,
            """
            SELECT * FROM payment_transactions
             WHERE payment_id = %s AND status = 'PENDING'
             ORDER BY created_at
            """,
            (row["id"],),
        )
        return {"payment": _to_payment(row), "transactions": [_to_transaction(r) for r in tx_rows]}


def pending_operations(older_than_ms, younger_than_ms, limit):
    with db.connection() as conn:
        rows = db.fetch_all(
            conn,
            """
            SELECT t.*, to_jsonb(p) AS payment
              FROM payment_transactions t
              JOIN payments p ON p.id = t.payment_id
             WHERE t.status = 'PENDING'
               AND t.created_at <= now() - make_interval(secs => %s::double precision / 1000)
               AND t.created_at >= now() - make_interval(secs => %s::double precision / 1000)
             ORDER BY t.created_at
             LIMIT %s
            """,
            (older_than_ms, younger_than_ms, limit),
        )
    result = []
    for row in rows:
        pay = row["payment"]
        if isinstance(pay, str):
            pay = json.loads(pay)
        result.append({"payment": _to_payment(pay), "transaction": _to_transaction(row)})
    return result


def history_of_order(order_id):
    with db.connection() as conn:
        pay_rows = db.fetch_all(
            conn,
            "SELECT * FROM payments WHERE order_id = %s ORDER BY created_at",
            (order_id,),
        )
        tx_rows = db.fetch_all(
            conn,
            """
            SELECT t.* FROM payment_transactions t
              JOIN payments p ON p.id = t.payment_id
             WHERE p.order_id = %s
             ORDER BY t.created_at
            """,
            (order_id,),
        )
    return {
        "payments": [_to_payment(r) for r in pay_rows],
        "transactions": [_to_transaction(r) for r in tx_rows],
    }
