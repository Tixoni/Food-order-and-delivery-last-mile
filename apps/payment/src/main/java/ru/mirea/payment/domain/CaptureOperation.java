package ru.mirea.payment.domain;

import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CaptureOperation extends PaymentOperation {
    public static final CaptureOperation INSTANCE = new CaptureOperation();

    private CaptureOperation() {}

    @Override
    public OperationType type() {
        return OperationType.CAPTURE;
    }

    @Override
    public ProviderOutcome executeAtProvider(PaymentProvider provider, Payment payment, TransactionRecord tx) {
        provider.capture(payment.providerPaymentId(), tx.amount(), tx.idempotencyKey());
        return ProviderOutcome.ok(null);
    }

    @Override
    public Completion applyOutcome(Payment payment, TransactionRecord tx, ProviderOutcome outcome, Instant at) {
        payment.markCaptured(at);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paymentId", payment.id());
        body.put("status", "CAPTURED");
        body.put("amount", tx.amount());
        return succeeded(body, List.of(events().captured(payment, at)), null);
    }

    @Override
    public boolean happenedAtProvider(Payment payment, TransactionRecord tx, ProviderPaymentStatus status) {
        return "succeeded".equals(status.status());
    }
}
