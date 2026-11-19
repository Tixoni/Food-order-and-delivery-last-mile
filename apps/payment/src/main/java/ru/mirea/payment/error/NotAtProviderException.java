package ru.mirea.payment.error;

/** Маркер: проверяемая при сверке операция не подтвердилась у провайдера. */
public final class NotAtProviderException extends RuntimeException {
    public NotAtProviderException() {
        super("операция не подтверждена у провайдера");
    }
}
