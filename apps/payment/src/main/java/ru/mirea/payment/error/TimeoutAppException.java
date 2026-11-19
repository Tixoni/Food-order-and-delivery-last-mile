package ru.mirea.payment.error;

import java.util.Map;

public final class TimeoutAppException extends ExternalServiceException {
    public TimeoutAppException(String message, Map<String, Object> details) {
        super(504, "EXTERNAL_TIMEOUT", message, details);
    }
}
