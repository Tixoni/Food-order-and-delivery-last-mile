"""Тесты денежных преобразований и конечного автомата платежа."""

import pytest

from payment import clock, domain, errors, money


def test_money_conversion_roundtrip():
    assert money.to_provider_value(39050) == "390.50"
    assert money.to_provider_value(100) == "1.00"
    assert money.to_provider_value(5) == "0.05"
    assert money.from_provider_value("390.5") == 39050
    assert money.from_provider_value("1000.00") == 100000
    assert money.from_provider_value("42") == 4200


@pytest.mark.parametrize("bad", [0, -100, 12.5, True, "100", None])
def test_money_rejects_invalid_amounts(bad):
    with pytest.raises(Exception) as exc:
        money.assert_amount(bad)
    assert errors.app_info(exc.value)["status"] == 422


@pytest.mark.parametrize("bad", ["", "-10.00", "10.123", "abc"])
def test_money_rejects_bad_provider_string(bad):
    with pytest.raises(Exception) as exc:
        money.from_provider_value(bad)
    assert errors.app_info(exc.value)["status"] == 422


def test_payment_lifecycle_authorize_capture_partial_and_full_refund():
    now = clock.utcnow()
    p = domain.open_payment("p-1", "o-1", "c-1", 100_000)
    assert domain.refundable_amount(p) == 0

    domain.mark_authorized(p, "yk-1", now)
    assert p["status"] == "AUTHORIZED"
    assert domain.plan_capture(p) == {"type": "CAPTURE", "amount": 100_000}

    domain.mark_captured(p, now)
    assert p["status"] == "CAPTURED"
    assert domain.refundable_amount(p) == 100_000

    with pytest.raises(Exception) as exc:
        domain.plan_void(p)
    assert errors.app_info(exc.value)["status"] == 422

    domain.mark_refunded(p, 30_000)
    assert p["status"] == "PARTIALLY_REFUNDED"
    assert domain.refundable_amount(p) == 70_000

    with pytest.raises(Exception) as exc:
        domain.plan_refund(p, 70_001)
    assert errors.app_info(exc.value)["status"] == 422

    domain.mark_refunded(p, 70_000)
    assert p["status"] == "REFUNDED"
    assert domain.refundable_amount(p) == 0


def test_void_on_pending_or_declined_is_noop_and_on_authorized_succeeds():
    now = clock.utcnow()
    p = domain.open_payment("p-2", "o-2", "c-1", 50_000)
    assert domain.plan_void(p) is None
    domain.mark_authorized(p, "yk-2", now)
    assert domain.plan_void(p) == {"type": "VOID", "amount": 50_000}
    domain.mark_voided(p)
    assert p["status"] == "VOIDED"
    assert domain.plan_void(p) is None
