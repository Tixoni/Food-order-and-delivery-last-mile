package ru.mirea.payment.app;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Структурированный JSON-журнал (без тел запросов/ответов провайдера — SEC-3). */
public final class StructuredLogger {
    private static final Map<String, Integer> LEVELS = Map.of(
            "debug", 10,
            "info", 20,
            "warn", 30,
            "error", 40
    );

    private static volatile int minLevel = 20;

    private final String component;

    public StructuredLogger(String component) {
        this.component = component;
    }

    public static void configure(String level) {
        minLevel = LEVELS.getOrDefault(level, 20);
    }

    public void debug(String message, Map<String, Object> fields) { emit("debug", message, fields); }
    public void info(String message, Map<String, Object> fields) { emit("info", message, fields); }
    public void warn(String message, Map<String, Object> fields) { emit("warn", message, fields); }
    public void error(String message, Map<String, Object> fields) { emit("error", message, fields); }

    private void emit(String level, String message, Map<String, Object> fields) {
        if (LEVELS.getOrDefault(level, 20) < minLevel) {
            return;
        }
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("timestamp", IsoDates.format(Instant.now()));
        rec.put("level", level);
        rec.put("service", "payment");
        rec.put("component", component);
        rec.put("correlationId", CorrelationContext.current());
        rec.put("message", message);
        if (fields != null) {
            for (Map.Entry<String, Object> e : fields.entrySet()) {
                if (e.getValue() != null) {
                    rec.put(e.getKey(), e.getValue());
                }
            }
        }
        System.out.println(JsonCodec.stringify(rec));
    }
}
