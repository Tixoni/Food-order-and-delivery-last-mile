"""Доменные события платежей — топик `payment.events`, ключ партиции `orderId`."""

import uuid

from . import clock
from .context import get_correlation_id

TOPIC = "payment.events"
AGGREGATE = "Payment"

AUTHORIZED = "PaymentAuthorized"
CAPTURED = "PaymentCaptured"
VOIDED = "PaymentVoided"
REFUNDED = "PaymentRefunded"
FAILED = "PaymentFailed"


def _event(payment, event_type, payload, at):
    body = {"orderId": payment["order_id"], "paymentId": payment["id"]}
    body.update(payload)
    return {
        "messageId": str(uuid.uuid4()),
        "eventType": event_type,
        "eventVersion": 1,
        "aggregateType": AGGREGATE,
        "aggregateId": payment["id"],
        "occurredAt": clock.iso(at),
        "correlationId": get_correlation_id(),
        "payload": body,
    }


def authorized(payment, at):
    return _event(payment, AUTHORIZED, {"amount": payment["amount"]}, at)


def captured(payment, at):
    return _event(payment, CAPTURED, {"amount": payment["amount"]}, at)


def voided(payment, at):
    return _event(payment, VOIDED, {"amount": payment["amount"]}, at)


def refunded(payment, amount, at):
    return _event(
        payment,
        REFUNDED,
        {"amount": amount, "refundedTotal": payment["refunded_amount"]},
        at,
    )


def failed(payment, operation, reason, at):
    return _event(payment, FAILED, {"operation": operation, "reason": reason}, at)
