package ru.mirea.payment.port;

/** Порт внешнего платёжного провайдера (Anti-Corruption Layer, контракт ЮKassa). */
public interface PaymentProvider {
    HoldResult hold(HoldRequest request);
    void capture(String providerPaymentId, long amount, String idempotencyKey);
    void cancel(String providerPaymentId, String idempotencyKey);
    String refund(String providerPaymentId, long amount, String idempotencyKey);
    ProviderPaymentStatus status(String providerPaymentId);
}
