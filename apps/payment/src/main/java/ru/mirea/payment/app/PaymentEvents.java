package ru.mirea.payment.app;

import ru.mirea.payment.domain.OperationType;
import ru.mirea.payment.domain.Payment;
import ru.mirea.payment.port.DomainEvent;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class PaymentEvents {
    public static final String TOPIC = "payment.events";
    public static final PaymentEvents INSTANCE = new PaymentEvents();

    private PaymentEvents() {}

    public DomainEvent authorized(Payment payment, Instant at) {
        return make(payment, "PaymentAuthorized", Map.of("amount", payment.amount()), at);
    }

    public DomainEvent captured(Payment payment, Instant at) {
        return make(payment, "PaymentCaptured", Map.of("amount", payment.amount()), at);
    }

    public DomainEvent voided(Payment payment, Instant at) {
        return make(payment, "PaymentVoided", Map.of("amount", payment.amount()), at);
    }

    public DomainEvent refunded(Payment payment, long amount, Instant at) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("amount", amount);
        extra.put("refundedTotal", payment.refundedAmount());
        return make(payment, "PaymentRefunded", extra, at);
    }

    public DomainEvent failed(Payment payment, OperationType op, String reason, Instant at) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("operation", op.name());
        extra.put("reason", reason);
        return make(payment, "PaymentFailed", extra, at);
    }

    private DomainEvent make(Payment payment, String eventType, Map<String, Object> extra, Instant at) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", payment.orderId());
        payload.put("paymentId", payment.id());
        payload.putAll(extra);
        return new DomainEvent(
                UUID.randomUUID().toString(),
                eventType,
                1,
                "Payment",
                payment.id(),
                IsoDates.format(at),
                CorrelationContext.current(),
                payload
        );
    }
}
