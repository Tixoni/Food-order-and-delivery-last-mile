"""Конфигурация платёжного сервиса из переменных окружения."""

import os

DEV_INTERNAL_TOKEN = "payment-internal-dev-token"
DEV_PROVIDER_SECRET = "test_provider_dev_secret"


def _required(env, name, fallback=None):
    value = env.get(name)
    if value is None or value == "":
        value = fallback
    if value is None or value == "":
        raise ValueError(f"не задана обязательная переменная окружения {name}")
    return value


def _positive_int(env, name, fallback):
    raw = env.get(name)
    if raw is None or raw == "":
        return fallback
    try:
        value = int(raw)
    except ValueError as exc:
        raise ValueError(f"переменная окружения {name} должна быть целым положительным числом") from exc
    if value <= 0:
        raise ValueError(f"переменная окружения {name} должна быть целым положительным числом")
    return value


def load_config(env=None):
    source = os.environ if env is None else env
    level = source.get("LOG_LEVEL") or "info"
    if level not in ("debug", "info", "warn", "error"):
        raise ValueError(f"недопустимое значение LOG_LEVEL: {level}")
    node_env = source.get("NODE_ENV") or "development"

    internal_token = _required(source, "PAYMENT_INTERNAL_TOKEN", DEV_INTERNAL_TOKEN)
    secret_key = _required(source, "PROVIDER_SECRET_KEY", DEV_PROVIDER_SECRET)
    if node_env == "production" and source.get("ALLOW_DEV_SECRETS") != "true":
        if internal_token == DEV_INTERNAL_TOKEN or secret_key == DEV_PROVIDER_SECRET:
            raise ValueError(
                "в production нужны собственные PAYMENT_INTERNAL_TOKEN и PROVIDER_SECRET_KEY "
                "(для учебного стенда — ALLOW_DEV_SECRETS=true)"
            )

    brokers = [
        item.strip()
        for item in _required(source, "KAFKA_BROKERS", "localhost:19092").split(",")
        if item.strip()
    ]
    return {
        "port": _positive_int(source, "PAYMENT_PORT", 3003),
        "node_env": node_env,
        "log_level": level,
        "database": {
            "host": _required(source, "POSTGRES_HOST", "localhost"),
            "port": _positive_int(source, "POSTGRES_PORT", 15432),
            "user": _required(source, "POSTGRES_USER", "app"),
            "password": _required(source, "POSTGRES_PASSWORD", "app"),
            "dbname": _required(source, "PAYMENT_DB", "payment_db"),
        },
        "kafka": {
            "brokers": brokers,
            "client_id": source.get("KAFKA_CLIENT_ID") or "payment",
        },
        "outbox": {
            "poll_interval_ms": _positive_int(source, "OUTBOX_POLL_INTERVAL_MS", 500),
            "batch_size": _positive_int(source, "OUTBOX_BATCH_SIZE", 100),
        },
        "internal_token": internal_token,
        "provider": {
            "url": _required(source, "PROVIDER_URL", "http://localhost:13010").rstrip("/"),
            "shop_id": _required(source, "PROVIDER_SHOP_ID", "food-delivery-shop"),
            "secret_key": secret_key,
            "timeout_ms": _positive_int(source, "PROVIDER_TIMEOUT_MS", 800),
            "retry": {
                "attempts": _positive_int(source, "PROVIDER_RETRY_ATTEMPTS", 2),
                "base_delay_ms": _positive_int(source, "PROVIDER_RETRY_BASE_MS", 100),
                "max_delay_ms": _positive_int(source, "PROVIDER_RETRY_MAX_MS", 300),
            },
            "breaker": {
                "failure_threshold": _positive_int(source, "CIRCUIT_FAILURE_THRESHOLD", 5),
                "open_duration_ms": _positive_int(source, "CIRCUIT_OPEN_MS", 10_000),
            },
        },
        "reconcile": {
            "interval_ms": _positive_int(source, "RECONCILE_INTERVAL_MS", 10_000),
            "after_ms": _positive_int(source, "RECONCILE_AFTER_MS", 30_000),
            "window_ms": _positive_int(source, "RECONCILE_WINDOW_MS", 60 * 60 * 1000),
            "batch_size": _positive_int(source, "RECONCILE_BATCH_SIZE", 20),
            "in_flight_ms": _positive_int(source, "PAYMENT_IN_FLIGHT_MS", 5_000),
        },
    }
