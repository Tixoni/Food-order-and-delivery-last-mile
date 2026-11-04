"""Тесты адаптера провайдера ЮKassa и размыкателя цепи (Circuit Breaker)."""

import json

import pytest

from payment import breaker, errors, provider


def _cfg():
    return {
        "url": "http://provider.local",
        "shop_id": "shop-1",
        "secret_key": "secret-1",
        "timeout_ms": 500,
        "retry": {"attempts": 2, "base_delay_ms": 1, "max_delay_ms": 5},
        "breaker": {"failure_threshold": 3, "open_duration_ms": 10_000},
    }


def test_circuit_breaker_opens_on_5xx_and_recovers_after_open_duration():
    now_clock = [100.0]
    calls = []

    def fake_http(method, url, headers, body, timeout_sec):
        calls.append((method, url))
        if len(calls) <= 3:
            return 500, b'{"description":"boom"}'
        return 200, json.dumps({"id": "yk-ok", "status": "waiting_for_capture"}).encode()

    cfg = _cfg()
    cfg["retry"]["attempts"] = 1
    prov = provider.create_provider(
        cfg,
        http_call=fake_http,
        sleep_fn=lambda _: None,
        now_fn=lambda: now_clock[0],
    )

    for i in range(3):
        with pytest.raises(Exception) as exc:
            provider.hold(prov, "ord-1", 10_000, "RUB", f"k-{i}")
        assert errors.app_info(exc.value)["status"] == 502

    assert breaker.breaker_state(prov["breaker"]) == "OPEN"

    # Цепь разомкнута — сетевой вызов вообще не делается
    with pytest.raises(Exception) as exc:
        provider.hold(prov, "ord-1", 10_000, "RUB", "k-fast")
    assert errors.is_circuit_open(exc.value)
    assert len(calls) == 3

    # Через 10 секунд цепь переходит в HALF_OPEN и замыкается после успеха
    now_clock[0] += 10.5
    res = provider.hold(prov, "ord-1", 10_000, "RUB", "k-rec")
    assert res["held"] is True
    assert breaker.breaker_state(prov["breaker"]) == "CLOSED"


def test_4xx_business_rejection_does_not_trip_breaker():
    def fake_http(method, url, headers, body, timeout_sec):
        return 400, json.dumps({"code": "invalid_request", "description": "already canceled"}).encode()

    cfg = _cfg()
    cfg["retry"]["attempts"] = 2
    prov = provider.create_provider(cfg, http_call=fake_http, sleep_fn=lambda _: None)

    for i in range(5):
        with pytest.raises(Exception) as exc:
            provider.cancel(prov, "yk-1", f"k-{i}")
        assert errors.provider_rejected_info(exc.value)["code"] == "invalid_request"

    assert breaker.breaker_state(prov["breaker"]) == "CLOSED"
