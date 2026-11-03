"""Пул соединений PostgreSQL и короткие транзакции (без ORM)."""

import time
from contextlib import contextmanager

from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

_state = {"pool": None}


def init_pool(db_config):
    conninfo = (
        f"host={db_config['host']} port={db_config['port']} "
        f"dbname={db_config['dbname']} user={db_config['user']} password={db_config['password']}"
    )
    pool = ConnectionPool(
        conninfo=conninfo,
        min_size=1,
        max_size=16,
        open=True,
        kwargs={"row_factory": dict_row},
    )
    _state["pool"] = pool
    return pool


def close_pool():
    pool = _state["pool"]
    _state["pool"] = None
    if pool is not None:
        pool.close()


@contextmanager
def connection():
    pool = _state["pool"]
    if pool is None:
        raise RuntimeError("пул базы данных не инициализирован")
    with pool.connection() as conn:
        yield conn


@contextmanager
def transaction():
    with connection() as conn, conn.transaction():
        yield conn


def fetch_one(conn, sql, params=None):
    with conn.cursor() as cur:
        cur.execute(sql, params or ())
        return cur.fetchone()


def fetch_all(conn, sql, params=None):
    with conn.cursor() as cur:
        cur.execute(sql, params or ())
        return cur.fetchall()


def execute(conn, sql, params=None):
    with conn.cursor() as cur:
        cur.execute(sql, params or ())
        return cur.rowcount


def readiness():
    started = time.monotonic()
    try:
        with connection() as conn:
            fetch_one(conn, "SELECT 1")
        return {"status": "ok", "ms": round((time.monotonic() - started) * 1000)}
    except Exception as exc:  # noqa: BLE001 — проверка готовности возвращает статус fail
        return {"status": "fail", "error": str(exc)}
