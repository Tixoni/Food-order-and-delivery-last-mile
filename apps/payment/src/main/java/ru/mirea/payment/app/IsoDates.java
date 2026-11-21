package ru.mirea.payment.app;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public final class IsoDates {
    private static final DateTimeFormatter FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private IsoDates() {}

    public static String format(Instant instant) {
        return instant == null ? null : FORMATTER.format(instant);
    }

    public static Instant parse(String raw) {
        return raw == null || raw.isBlank() ? null : Instant.parse(raw.trim());
    }
}
