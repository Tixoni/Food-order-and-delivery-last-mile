package ru.mirea.payment.error;

import java.util.Map;

public final class UnauthorizedException extends AppException {
    public UnauthorizedException(String message) {
        super(401, "UNAUTHORIZED", message, Map.of());
    }
}
