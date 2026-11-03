"""Фоновые задачи сервиса платежей: публикатор Outbox и сверка зависших операций."""

import threading

from . import log, operations, outbox


def _loop(stop_event, interval_sec, name, tick_fn):
    while not stop_event.wait(interval_sec):
        try:
            tick_fn()
        except Exception as exc:  # noqa: BLE001 — фоновый цикл не должен падать при временных сбоях
            log.warn("ошибка фоновой задачи", component=name, error=str(exc))


def reconcile_tick(deps, reconcile_cfg):
    pending = deps["store"]["pending_operations"](
        reconcile_cfg["after_ms"],
        reconcile_cfg["window_ms"],
        reconcile_cfg["batch_size"],
    )
    settled = 0
    for item in pending:
        tx = item["transaction"]
        try:
            if operations.reconcile_operation(deps, item):
                settled += 1
                log.info(
                    "незавершённая операция сверена с провайдером и закрыта",
                    component="reconciler",
                    transactionId=tx["id"],
                    type=tx["type"],
                )
        except Exception as exc:  # noqa: BLE001 — провайдер может быть временно недоступен
            log.warn(
                "сверка операции не удалась",
                component="reconciler",
                transactionId=tx["id"],
                type=tx["type"],
                error=str(exc),
            )
    return settled


def start_background(cfg, deps):
    stop_event = threading.Event()
    threads = [
        threading.Thread(
            target=_loop,
            args=(
                stop_event,
                cfg["outbox"]["poll_interval_ms"] / 1000.0,
                "outbox",
                lambda: outbox.publish_batch(cfg["kafka"], cfg["outbox"]["batch_size"]),
            ),
            daemon=True,
            name="payment-outbox",
        ),
        threading.Thread(
            target=_loop,
            args=(
                stop_event,
                cfg["reconcile"]["interval_ms"] / 1000.0,
                "reconciler",
                lambda: reconcile_tick(deps, cfg["reconcile"]),
            ),
            daemon=True,
            name="payment-reconciler",
        ),
    ]
    for thread in threads:
        thread.start()
    return {"stop": stop_event, "threads": threads}


def stop_background(handle):
    handle["stop"].set()
    for thread in handle["threads"]:
        thread.join(timeout=3.0)
