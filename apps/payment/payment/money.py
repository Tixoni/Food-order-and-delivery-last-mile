"""Денежные операции в целых копейках и перевод в строковый формат ЮKassa."""

import re

from . import errors

PROVIDER_VALUE_RE = re.compile(r"^(\d{1,12})(?:\.(\d{1,2}))?$")


def assert_amount(value, field="amount"):
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        raise errors.domain_rule(
            f"{field}: сумма должна быть целым положительным числом копеек",
            {field: value},
        )


def to_provider_value(kopecks):
    """39050 → '390.50'."""
    assert_amount(kopecks)
    rubles, rest = divmod(kopecks, 100)
    return f"{rubles}.{rest:02d}"


def from_provider_value(value):
    """'390.5' → 39050."""
    match = PROVIDER_VALUE_RE.match(str(value).strip())
    if not match:
        raise errors.domain_rule("провайдер вернул сумму неверного вида", {"value": value})
    rubles = int(match.group(1))
    fraction = (match.group(2) or "").ljust(2, "0")
    return rubles * 100 + int(fraction)
