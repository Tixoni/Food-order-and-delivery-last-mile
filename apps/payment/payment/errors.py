"""
Ошибки платёжного сервиса — без классов (процедурный стиль).

К обычному `Exception` прикладывается словарь `app` с кодом HTTP и кодом ошибки,
совпадающим с форматом ответов остальных сервисов системы.
"""


def app_error(status, code, message, details=None):
    error = Exception(message)
    error.app = {
        "status": status,
        "code": code,
        "message": message,
        "details": details or {},
    }
    return error


def app_info(error):
    return getattr(error, "app", None)


def validation(message, details=None):
    return app_error(400, "VALIDATION_FAILED", message, details)


def unauthorized(message, details=None):
    return app_error(401, "UNAUTHORIZED", message, details)


def conflict(message, details=None):
    return app_error(409, "CONFLICT", message, details)


def domain_rule(message, details=None):
    return app_error(422, "DOMAIN_RULE_VIOLATED", message, details)


def external(message, details=None):
    return app_error(502, "EXTERNAL_SERVICE_FAILED", message, details)


def timeout(message, details=None):
    return app_error(504, "EXTERNAL_TIMEOUT", message, details)


def provider_rejected(message, code="invalid_request"):
    error = Exception(message)
    error.provider_rejected = {"code": code, "message": message}
    return error


def provider_rejected_info(error):
    return getattr(error, "provider_rejected", None)


def circuit_open(name):
    error = external(f"цепь зависимости {name} разомкнута", {"circuit": name})
    error.circuit_open = True
    return error


def is_circuit_open(error):
    return bool(getattr(error, "circuit_open", False))


def is_dependency_failure(error):
    info = app_info(error)
    return info is not None and info["status"] in (502, 503, 504)


def not_at_provider():
    error = Exception("операция не подтверждена у провайдера")
    error.not_at_provider = True
    return error


def is_not_at_provider(error):
    return bool(getattr(error, "not_at_provider", False))
