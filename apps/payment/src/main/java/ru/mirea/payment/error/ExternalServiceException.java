package ru.mirea.payment.error;

import java.util.Map;

public class ExternalServiceException extends AppException {
    public ExternalServiceException(String message, Map<String, Object> details) {
        super(502, "EXTERNAL_SERVICE_FAILED", message, details);
    }

    protected ExternalServiceException(int status, String code, String message, Map<String, Object> details) {
        super(status, code, message, details);
    }
}
