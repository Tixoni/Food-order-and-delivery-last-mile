"""Структурированный JSON-журнал (без тел запросов и ответов провайдера — SEC-3)."""

import json
import sys

from . import clock
from .context import get_correlation_id

LEVELS = {"debug": 10, "info": 20, "warn": 30, "error": 40}
_state = {"level": 20}


def configure(level_name):
    _state["level"] = LEVELS.get(level_name, 20)


def _emit(level_name, message, **fields):
    if LEVELS.get(level_name, 20) < _state["level"]:
        return
    record = {
        "timestamp": clock.iso(clock.utcnow()),
        "level": level_name,
        "service": "payment",
        "correlationId": get_correlation_id(),
        "message": message,
    }
    for key, value in fields.items():
        if value is not None:
            record[key] = value
    sys.stdout.write(json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n")
    sys.stdout.flush()


def debug(message, **fields):
    _emit("debug", message, **fields)


def info(message, **fields):
    _emit("info", message, **fields)


def warn(message, **fields):
    _emit("warn", message, **fields)


def error(message, **fields):
    _emit("error", message, **fields)
