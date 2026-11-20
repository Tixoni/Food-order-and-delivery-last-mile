package ru.mirea.payment.domain;

import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class RefundOperation extends PaymentOperation {
    public static final RefundOperation INSTANCE = new RefundOperation();

    private RefundOperation() {}

    @Override
    public OperationType type() {
        return OperationType.REFUND;
    }

    @Override
    public ProviderOutcome executeAtProvider(PaymentProvider provider, Payment payment, TransactionRecord tx) {
        String refundId = provider.refund(payment.providerPaymentId(), tx.amount(), tx.idempotencyKey());
        return ProviderOutcome.ok(refundId);
    }

    @Override
    public Completion applyOutcome(Payment payment, TransactionRecord tx, ProviderOutcome outcome, Instant at) {
        payment.markRefunded(Money.of(tx.amount()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paymentId", payment.id());
        body.put("status", payment.status().name());
        body.put("refundedTotal", payment.refundedAmount());
        return succeeded(body, List.of(events().refunded(payment, tx.amount(), at)), outcome.providerRef());
    }

    @Override
    public boolean happenedAtProvider(Payment payment, TransactionRecord tx, ProviderPaymentStatus status) {
        return status.refundedAmount() >= payment.refundedAmount() + tx.amount();
    }
}
