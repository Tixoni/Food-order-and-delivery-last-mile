package ru.mirea.payment.error;

import java.util.Collections;
import java.util.Map;

/** Базовое исключение платёжного сервиса с HTTP-статусом и машиночитаемым кодом. */
public abstract class AppException extends RuntimeException {
    private final int status;
    private final String code;
    private final Map<String, Object> details;

    protected AppException(int status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details == null ? Collections.emptyMap() : Map.copyOf(details);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public boolean isDependencyFailure() {
        return status == 502 || status == 503 || status == 504;
    }
}
