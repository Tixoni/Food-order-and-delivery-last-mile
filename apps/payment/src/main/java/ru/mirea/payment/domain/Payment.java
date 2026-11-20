package ru.mirea.payment.domain;

import ru.mirea.payment.error.DomainRuleException;
import ru.mirea.payment.port.OperationPlan;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;

/**
 * Агрегат платежа и конечный автомат его переходов.
 *
 *   PENDING ──authorize──▶ AUTHORIZED ──capture──▶ CAPTURED ──refund──▶ PARTIALLY_REFUNDED / REFUNDED
 *      │                      │
 *      └──decline──▶ DECLINED └──void──▶ VOIDED
 */
public final class Payment {
    private final String id;
    private final String orderId;
    private final String customerId;
    private final long amount;
    private long refundedAmount;
    private PaymentStatus status;
    private String providerPaymentId;
    private Instant authorizedAt;
    private Instant capturedAt;
    private int version;

    private Payment(
            String id,
            String orderId,
            String customerId,
            long amount,
            long refundedAmount,
            PaymentStatus status,
            String providerPaymentId,
            Instant authorizedAt,
            Instant capturedAt,
            int version
    ) {
        this.id = id;
        this.orderId = orderId;
        this.customerId = customerId;
        this.amount = amount;
        this.refundedAmount = refundedAmount;
        this.status = status;
        this.providerPaymentId = providerPaymentId;
        this.authorizedAt = authorizedAt;
        this.capturedAt = capturedAt;
        this.version = version;
    }

    public static Payment open(String id, String orderId, String customerId, Money money) {
        return new Payment(id, orderId, customerId, money.kopecks(), 0, PaymentStatus.PENDING, null, null, null, 1);
    }

    public static Payment restore(
            String id,
            String orderId,
            String customerId,
            long amount,
            long refundedAmount,
            PaymentStatus status,
            String providerPaymentId,
            Instant authorizedAt,
            Instant capturedAt,
            int version
    ) {
        return new Payment(
                id, orderId, customerId, amount, refundedAmount, status, providerPaymentId, authorizedAt, capturedAt, version
        );
    }

    public Payment copy() {
        return restore(
                id, orderId, customerId, amount, refundedAmount, status, providerPaymentId, authorizedAt, capturedAt, version
        );
    }

    public String id() { return id; }
    public String orderId() { return orderId; }
    public String customerId() { return customerId; }
    public long amount() { return amount; }
    public long refundedAmount() { return refundedAmount; }
    public PaymentStatus status() { return status; }
    public String providerPaymentId() { return providerPaymentId; }
    public Instant authorizedAt() { return authorizedAt; }
    public Instant capturedAt() { return capturedAt; }
    public int version() { return version; }
    public void bumpVersion() { this.version += 1; }

    public long refundable() {
        return status.isCapturedFamily() ? amount - refundedAmount : 0;
    }

    public OperationPlan planCapture() {
        require(EnumSet.of(PaymentStatus.AUTHORIZED), "списать можно только захолдированный платёж");
        return new OperationPlan(OperationType.CAPTURE, amount);
    }

    public OperationPlan planVoid() {
        if (status.isCapturedFamily()) {
            throw new DomainRuleException(
                    "нельзя снять холд со списанного платежа — нужен возврат",
                    Map.of("status", status.name())
            );
        }
        if (status != PaymentStatus.AUTHORIZED) {
            return null;
        }
        return new OperationPlan(OperationType.VOID, amount);
    }

    public OperationPlan planRefund(Money requested) {
        require(EnumSet.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED),
                "вернуть можно только списанные средства");
        long left = refundable();
        if (requested.kopecks() > left) {
            throw new DomainRuleException(
                    "сумма возврата больше, чем осталось вернуть",
                    Map.of("requested", requested.kopecks(), "refundable", left)
            );
        }
        return new OperationPlan(OperationType.REFUND, requested.kopecks());
    }

    public void markAuthorized(String providerId, Instant at) {
        require(EnumSet.of(PaymentStatus.PENDING), "холд уже обработан");
        this.status = PaymentStatus.AUTHORIZED;
        this.providerPaymentId = providerId;
        this.authorizedAt = at;
    }

    public void markDeclined(String providerId) {
        require(EnumSet.of(PaymentStatus.PENDING), "холд уже обработан");
        this.status = PaymentStatus.DECLINED;
        this.providerPaymentId = providerId;
    }

    public void markCaptured(Instant at) {
        require(EnumSet.of(PaymentStatus.AUTHORIZED), "списать можно только захолдированный платёж");
        this.status = PaymentStatus.CAPTURED;
        this.capturedAt = at;
    }

    public void markVoided() {
        require(EnumSet.of(PaymentStatus.AUTHORIZED), "снять можно только действующий холд");
        this.status = PaymentStatus.VOIDED;
    }

    public void markRefunded(Money requested) {
        planRefund(requested);
        this.refundedAmount += requested.kopecks();
        this.status = this.refundedAmount == this.amount
                ? PaymentStatus.REFUNDED
                : PaymentStatus.PARTIALLY_REFUNDED;
    }

    private void require(EnumSet<PaymentStatus> allowed, String message) {
        if (!allowed.contains(status)) {
            throw new DomainRuleException(
                    message + ": платёж " + status.label(),
                    Map.of("status", status.name())
            );
        }
    }
}
