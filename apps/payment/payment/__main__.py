"""Точка входа сервиса платежей: `python -m payment`."""

import signal
import sys

from waitress import create_server

from . import api, background, config, db, log, provider, store


def build_deps(cfg):
    prov = provider.create_provider(cfg["provider"])
    return {
        "in_flight_ms": cfg["reconcile"]["in_flight_ms"],
        "store": {
            "start_authorization": store.start_authorization,
            "start_operation": store.start_operation,
            "finish_transaction": store.finish_transaction,
            "open_operations": store.open_operations,
            "pending_operations": store.pending_operations,
            "history_of_order": store.history_of_order,
        },
        "provider": {
            "hold": lambda order_id, amount, currency, key: provider.hold(
                prov, order_id, amount, currency, key
            ),
            "capture": lambda pid, amount, key: provider.capture(prov, pid, amount, key),
            "cancel": lambda pid, key: provider.cancel(prov, pid, key),
            "refund": lambda pid, amount, key: provider.refund(prov, pid, amount, key),
            "status": lambda pid: provider.status(prov, pid),
        },
    }


def main():
    cfg = config.load_config()
    log.configure(cfg["log_level"])
    db.init_pool(cfg["database"])
    deps = build_deps(cfg)
    bg = background.start_background(cfg, deps)
    wsgi_app = api.make_app(deps, cfg["internal_token"])
    server = create_server(wsgi_app, host="0.0.0.0", port=cfg["port"], threads=16)

    def shutdown(_signum, _frame):
        log.info("остановка сервиса платежей", component="main")
        server.close()

    signal.signal(signal.SIGINT, shutdown)
    signal.signal(signal.SIGTERM, shutdown)

    log.info("сервис платежей запущен (Python)", component="main", port=cfg["port"])
    try:
        server.run()
    finally:
        background.stop_background(bg)
        db.close_pool()


if __name__ == "__main__":
    main()
    sys.exit(0)
