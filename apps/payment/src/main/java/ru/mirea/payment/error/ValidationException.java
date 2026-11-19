package ru.mirea.payment.error;

import java.util.Map;

public final class ValidationException extends AppException {
    public ValidationException(String message) {
        super(400, "VALIDATION_FAILED", message, Map.of());
    }

    public ValidationException(String message, Map<String, Object> details) {
        super(400, "VALIDATION_FAILED", message, details);
    }
}
