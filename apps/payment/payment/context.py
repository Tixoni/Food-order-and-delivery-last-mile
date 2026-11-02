"""Сквозной идентификатор запроса (correlationId) в пределах потока."""

import threading
import uuid
from contextlib import contextmanager

_local = threading.local()


def accept_correlation_id(header_value):
    text = (header_value or "").strip()
    if text and len(text) <= 128:
        return text
    return str(uuid.uuid4())


def get_correlation_id():
    return getattr(_local, "correlation_id", None) or str(uuid.uuid4())


@contextmanager
def correlation(correlation_id):
    previous = getattr(_local, "correlation_id", None)
    _local.correlation_id = accept_correlation_id(correlation_id)
    try:
        yield _local.correlation_id
    finally:
        _local.correlation_id = previous
