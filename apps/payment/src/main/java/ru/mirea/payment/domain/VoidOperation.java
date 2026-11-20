package ru.mirea.payment.domain;

import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class VoidOperation extends PaymentOperation {
    public static final VoidOperation INSTANCE = new VoidOperation();

    private VoidOperation() {}

    @Override
    public OperationType type() {
        return OperationType.VOID;
    }

    @Override
    public ProviderOutcome executeAtProvider(PaymentProvider provider, Payment payment, TransactionRecord tx) {
        provider.cancel(payment.providerPaymentId(), tx.idempotencyKey());
        return ProviderOutcome.ok(null);
    }

    @Override
    public Completion applyOutcome(Payment payment, TransactionRecord tx, ProviderOutcome outcome, Instant at) {
        payment.markVoided();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paymentId", payment.id());
        body.put("voided", true);
        return succeeded(body, List.of(events().voided(payment, at)), null);
    }

    @Override
    public boolean happenedAtProvider(Payment payment, TransactionRecord tx, ProviderPaymentStatus status) {
        return "canceled".equals(status.status());
    }
}
