package ru.mirea.payment.domain;

import ru.mirea.payment.error.DomainRuleException;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Неизменяемый объект-значение денежной суммы в целых копейках. */
public record Money(long kopecks) {
    private static final Pattern PROVIDER_VALUE = Pattern.compile("^(\\d{1,12})(?:\\.(\\d{1,2}))?$");

    public Money {
        if (kopecks <= 0) {
            throw new DomainRuleException(
                    "amount: сумма должна быть целым положительным числом копеек",
                    Map.of("amount", kopecks)
            );
        }
    }

    public static Money of(long kopecks) {
        return new Money(kopecks);
    }

    /** 39050 → "390.50". */
    public String toProviderValue() {
        long rubles = kopecks / 100;
        long rest = kopecks % 100;
        return String.format("%d.%02d", rubles, rest);
    }

    /** "390.5" → 39050 копеек. */
    public static long fromProviderValue(String raw) {
        if (raw == null) {
            throw new DomainRuleException("провайдер вернул сумму неверного вида");
        }
        Matcher m = PROVIDER_VALUE.matcher(raw.trim());
        if (!m.matches()) {
            throw new DomainRuleException("провайдер вернул сумму неверного вида", Map.of("value", raw));
        }
        long rubles = Long.parseLong(m.group(1));
        String frac = m.group(2) == null ? "" : m.group(2);
        while (frac.length() < 2) {
            frac = frac + "0";
        }
        return rubles * 100 + Long.parseLong(frac);
    }
}
