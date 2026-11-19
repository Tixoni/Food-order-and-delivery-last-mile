package ru.mirea.payment.error;

import java.util.Map;

public final class ConflictException extends AppException {
    public ConflictException(String message, Map<String, Object> details) {
        super(409, "CONFLICT", message, details);
    }
}
