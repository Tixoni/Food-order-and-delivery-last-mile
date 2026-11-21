package ru.mirea.payment.app;

import java.util.UUID;
import java.util.function.Supplier;

public final class CorrelationContext {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private CorrelationContext() {}

    public static String accept(String header) {
        if (header != null) {
            String trimmed = header.trim();
            if (!trimmed.isEmpty() && trimmed.length() <= 128) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString();
    }

    public static String current() {
        String existing = CURRENT.get();
        return existing != null ? existing : UUID.randomUUID().toString();
    }

    public static <T> T runWith(String correlationId, Supplier<T> action) {
        String prev = CURRENT.get();
        CURRENT.set(accept(correlationId));
        try {
            return action.get();
        } finally {
            if (prev == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(prev);
            }
        }
    }
}
