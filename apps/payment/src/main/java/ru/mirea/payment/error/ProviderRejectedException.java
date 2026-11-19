package ru.mirea.payment.error;

/** Бизнес-отказ платёжного провайдера (4xx): повтор бессмысленен. */
public final class ProviderRejectedException extends RuntimeException {
    private final String code;

    public ProviderRejectedException(String message, String code) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
