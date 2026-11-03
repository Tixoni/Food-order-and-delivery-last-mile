"""Публикация доменных событий платежей из outbox_messages в Kafka (топик payment.events)."""

import json
import time

from confluent_kafka import KafkaException, Producer
from confluent_kafka.admin import AdminClient, NewTopic

from . import db, log
from .events import TOPIC

PARTITIONS = 3
TOPIC_RETRY_SECONDS = 5
SEND_TIMEOUT_SECONDS = 10

_state = {"producer": None, "topic_ready": False, "next_topic_attempt": 0.0}


def _servers(kafka_config):
    return ",".join(kafka_config["brokers"])


def ensure_topic(kafka_config):
    if _state["topic_ready"] or time.monotonic() < _state["next_topic_attempt"]:
        return
    _state["next_topic_attempt"] = time.monotonic() + TOPIC_RETRY_SECONDS
    admin = AdminClient({"bootstrap.servers": _servers(kafka_config), "log_level": 0})
    try:
        futures = admin.create_topics(
            [NewTopic(TOPIC, num_partitions=PARTITIONS, replication_factor=1)],
            request_timeout=5,
        )
        futures[TOPIC].result(timeout=10)
    except KafkaException as exc:
        if "TOPIC_ALREADY_EXISTS" not in str(exc):
            log.warn("топик событий не подготовлен", component="outbox", topic=TOPIC, error=str(exc))
            return
    except Exception as exc:  # noqa: BLE001 — брокер может быть ещё не готов
        log.warn("топик событий не подготовлен", component="outbox", topic=TOPIC, error=str(exc))
        return
    _state["topic_ready"] = True


def _producer(kafka_config):
    if _state["producer"] is None:
        _state["producer"] = Producer(
            {
                "bootstrap.servers": _servers(kafka_config),
                "client.id": kafka_config["client_id"],
                "enable.idempotence": True,
                "max.in.flight.requests.per.connection": 1,
                "message.timeout.ms": SEND_TIMEOUT_SECONDS * 1000,
                "log_level": 0,
            }
        )
    return _state["producer"]


def publish_batch(kafka_config, batch_size):
    ensure_topic(kafka_config)
    with db.transaction() as conn:
        rows = db.fetch_all(
            conn,
            """
            SELECT id, aggregate_id, event_type, payload, headers
              FROM outbox_messages
             WHERE published_at IS NULL
             ORDER BY id
             LIMIT %s
               FOR UPDATE SKIP LOCKED
            """,
            (batch_size,),
        )
        if not rows:
            return 0

        producer = _producer(kafka_config)
        delivery_errors = []

        def on_delivery(err, _msg):
            if err is not None:
                delivery_errors.append(str(err))

        for row in rows:
            headers = row["headers"] or {}
            if isinstance(headers, str):
                headers = json.loads(headers)
            payload = row["payload"]
            value = (
                payload.encode("utf-8")
                if isinstance(payload, str)
                else json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            )
            key = str(headers.get("partitionKey") or row["aggregate_id"]).encode("utf-8")
            kafka_headers = [(k, str(v).encode("utf-8")) for k, v in headers.items() if v is not None]
            producer.produce(TOPIC, key=key, value=value, headers=kafka_headers, callback=on_delivery)

        remaining = producer.flush(SEND_TIMEOUT_SECONDS)
        if remaining > 0 or delivery_errors:
            _state["producer"] = None
            raise RuntimeError(f"не удалось отправить пакет outbox: {delivery_errors or remaining}")

        ids = [row["id"] for row in rows]
        db.execute(conn, "UPDATE outbox_messages SET published_at = now() WHERE id = ANY(%s)", (ids,))
        return len(rows)
