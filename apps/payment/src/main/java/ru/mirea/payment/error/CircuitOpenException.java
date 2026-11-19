package ru.mirea.payment.error;

import java.util.Map;

public final class CircuitOpenException extends ExternalServiceException {
    public CircuitOpenException(String circuitName) {
        super("цепь зависимости " + circuitName + " разомкнута", Map.of("circuit", circuitName));
    }
}
