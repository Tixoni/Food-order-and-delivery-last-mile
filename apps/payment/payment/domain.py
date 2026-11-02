"""
Предметная область платежа и конечный автомат статусов (процедурно, над словарями).

    PENDING ──authorize──▶ AUTHORIZED ──capture──▶ CAPTURED ──refund──▶ PARTIALLY_REFUNDED / REFUNDED
       │                      │
       └──decline──▶ DECLINED └──void──▶ VOIDED
"""

from . import errors, money

CAPTURED_STATES = ("CAPTURED", "PARTIALLY_REFUNDED", "REFUNDED")

STATUS_TEXT = {
    "PENDING": "ожидает холда",
    "AUTHORIZED": "захолдирован",
    "CAPTURED": "списан",
    "PARTIALLY_REFUNDED": "частично возвращён",
    "REFUNDED": "возвращён",
    "DECLINED": "отклонён",
    "VOIDED": "холд снят",
}


def open_payment(payment_id, order_id, customer_id, amount):
    money.assert_amount(amount)
    return {
        "id": payment_id,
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


def refundable_amount(payment):
    if payment["status"] in CAPTURED_STATES:
        return payment["amount"] - payment["refunded_amount"]
    return 0


def _require_status(payment, allowed, message):
    status = payment["status"]
    if status not in allowed:
        text = STATUS_TEXT.get(status, status)
        raise errors.domain_rule(f"{message}: платёж {text}", {"status": status})


def plan_capture(payment):
    _require_status(payment, ("AUTHORIZED",), "списать можно только захолдированный платёж")
    return {"type": "CAPTURE", "amount": payment["amount"]}


def plan_void(payment):
    """Компенсация: без холда возвращает None, но для списанного — ошибка 422."""
    if payment["status"] in CAPTURED_STATES:
        raise errors.domain_rule(
            "нельзя снять холд со списанного платежа — нужен возврат",
            {"status": payment["status"]},
        )
    if payment["status"] != "AUTHORIZED":
        return None
    return {"type": "VOID", "amount": payment["amount"]}


def plan_refund(payment, amount):
    money.assert_amount(amount)
    _require_status(
        payment,
        ("CAPTURED", "PARTIALLY_REFUNDED"),
        "вернуть можно только списанные средства",
    )
    left = refundable_amount(payment)
    if amount > left:
        raise errors.domain_rule(
            "сумма возврата больше, чем осталось вернуть",
            {"requested": amount, "refundable": left},
        )
    return {"type": "REFUND", "amount": amount}


def mark_authorized(payment, provider_payment_id, at):
    _require_status(payment, ("PENDING",), "холд уже обработан")
    payment["status"] = "AUTHORIZED"
    payment["provider_payment_id"] = provider_payment_id
    payment["authorized_at"] = at


def mark_declined(payment, provider_payment_id):
    _require_status(payment, ("PENDING",), "холд уже обработан")
    payment["status"] = "DECLINED"
    payment["provider_payment_id"] = provider_payment_id


def mark_captured(payment, at):
    _require_status(payment, ("AUTHORIZED",), "списать можно только захолдированный платёж")
    payment["status"] = "CAPTURED"
    payment["captured_at"] = at


def mark_voided(payment):
    _require_status(payment, ("AUTHORIZED",), "снять можно только действующий холд")
    payment["status"] = "VOIDED"


def mark_refunded(payment, amount):
    plan_refund(payment, amount)
    payment["refunded_amount"] += amount
    payment["status"] = (
        "REFUNDED" if payment["refunded_amount"] == payment["amount"] else "PARTIALLY_REFUNDED"
    )
