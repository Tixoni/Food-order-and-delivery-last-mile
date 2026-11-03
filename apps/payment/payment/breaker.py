"""Размыкатель цепи (Circuit Breaker) и повторы с разбросом — процедурно, на словарях."""

import random
import threading
import time

from . import errors, log


def new_breaker(name, failure_threshold=5, open_duration_ms=10_000, now_fn=None):
    return {
        "name": name,
        "failure_threshold": failure_threshold,
        "open_duration_ms": open_duration_ms,
        "state": "CLOSED",
        "failures": 0,
        "opened_at": 0.0,
        "half_open_in_flight": False,
        "now": now_fn or time.monotonic,
        "lock": threading.Lock(),
    }


def breaker_state(breaker):
    with breaker["lock"]:
        _refresh_state(breaker)
        return breaker["state"]


def _refresh_state(breaker):
    if breaker["state"] == "OPEN":
        elapsed_ms = (breaker["now"]() - breaker["opened_at"]) * 1000.0
        if elapsed_ms >= breaker["open_duration_ms"]:
            breaker["state"] = "HALF_OPEN"
            breaker["half_open_in_flight"] = False
            log.warn(
                "состояние размыкателя провайдера изменилось",
                component="breaker",
                state="HALF_OPEN",
            )


def execute_with_breaker(breaker, fn, is_failure=None):
    is_failure = is_failure or errors.is_dependency_failure
    with breaker["lock"]:
        _refresh_state(breaker)
        if breaker["state"] == "OPEN":
            raise errors.circuit_open(breaker["name"])
        if breaker["state"] == "HALF_OPEN":
            if breaker["half_open_in_flight"]:
                raise errors.circuit_open(breaker["name"])
            breaker["half_open_in_flight"] = True

    try:
        result = fn()
    except Exception as exc:
        if is_failure(exc):
            with breaker["lock"]:
                if breaker["state"] == "HALF_OPEN":
                    breaker["state"] = "OPEN"
                    breaker["opened_at"] = breaker["now"]()
                    breaker["half_open_in_flight"] = False
                    log.warn(
                        "состояние размыкателя провайдера изменилось",
                        component="breaker",
                        state="OPEN",
                    )
                else:
                    breaker["failures"] += 1
                    if breaker["failures"] >= breaker["failure_threshold"]:
                        breaker["state"] = "OPEN"
                        breaker["opened_at"] = breaker["now"]()
                        log.warn(
                            "состояние размыкателя провайдера изменилось",
                            component="breaker",
                            state="OPEN",
                        )
        else:
            with breaker["lock"]:
                if breaker["state"] == "HALF_OPEN":
                    breaker["state"] = "CLOSED"
                    breaker["failures"] = 0
                    breaker["half_open_in_flight"] = False
                    log.warn(
                        "состояние размыкателя провайдера изменилось",
                        component="breaker",
                        state="CLOSED",
                    )
        raise

    with breaker["lock"]:
        if breaker["state"] != "CLOSED":
            log.warn(
                "состояние размыкателя провайдера изменилось",
                component="breaker",
                state="CLOSED",
            )
        breaker["state"] = "CLOSED"
        breaker["failures"] = 0
        breaker["half_open_in_flight"] = False
    return result


def retry_call(fn, attempts=2, base_delay_ms=100, max_delay_ms=300, retry_on=None, sleep_fn=None):
    retry_on = retry_on or (
        lambda err: errors.is_dependency_failure(err) and not errors.is_circuit_open(err)
    )
    sleep_fn = sleep_fn or time.sleep
    last_error = None
    for attempt in range(1, max(1, attempts) + 1):
        try:
            return fn()
        except Exception as exc:
            last_error = exc
            if attempt >= attempts or not retry_on(exc):
                raise
            delay = min(max_delay_ms, base_delay_ms * (2 ** (attempt - 1)))
            jitter = random.uniform(0.5, 1.0) * delay
            log.debug("повтор вызова провайдера", component="provider", attempt=attempt, error=str(exc))
            sleep_fn(jitter / 1000.0)
    raise last_error
