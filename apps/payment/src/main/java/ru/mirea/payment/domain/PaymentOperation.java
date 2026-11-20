package ru.mirea.payment.domain;

import ru.mirea.payment.app.PaymentEvents;
import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Иерархия платёжных операций (паттерн Strategy / Template Method).
 *
 * Вместо процедурного ветвления `if op_type == ...` из Python-версии каждый вид
 * операции инкапсулирует собственный вызов провайдера, переход агрегата и
 * правило сверки по состоянию провайдера.
 */
public abstract sealed class PaymentOperation
        permits AuthorizeOperation, CaptureOperation, VoidOperation, RefundOperation {

    public abstract OperationType type();

    /** Выполнить сетевой вызов провайдера и вернуть ссылку провайдера (если есть). */
    public abstract ProviderOutcome executeAtProvider(
            PaymentProvider provider,
            Payment payment,
            TransactionRecord tx
    );

    /** Применить успешный итог к агрегату и сформировать ответ и доменные события. */
    public abstract Completion applyOutcome(
            Payment payment,
            TransactionRecord tx,
            ProviderOutcome outcome,
            Instant at
    );

    /** Подтверждает ли состояние платежа у провайдера, что эта операция уже прошла. */
    public abstract boolean happenedAtProvider(
            Payment payment,
            TransactionRecord tx,
            ProviderPaymentStatus status
    );

    public record ProviderOutcome(boolean held, String providerRef, String declineReason) {
        public static ProviderOutcome ok(String providerRef) {
            return new ProviderOutcome(true, providerRef, null);
        }
    }

    public static PaymentOperation forType(OperationType type) {
        return switch (type) {
            case AUTHORIZE -> AuthorizeOperation.INSTANCE;
            case CAPTURE -> CaptureOperation.INSTANCE;
            case VOID -> VoidOperation.INSTANCE;
            case REFUND -> RefundOperation.INSTANCE;
        };
    }

    protected static Completion succeeded(Map<String, Object> result, List<ru.mirea.payment.port.DomainEvent> events, String ref) {
        return new Completion(TransactionStatus.SUCCEEDED, Map.of("result", result), ref, null, events);
    }

    protected static Completion failedDeclined(Map<String, Object> result, List<ru.mirea.payment.port.DomainEvent> events, String ref) {
        return new Completion(TransactionStatus.FAILED, Map.of("result", result), ref, "DECLINED", events);
    }

    protected static PaymentEvents events() {
        return PaymentEvents.INSTANCE;
    }
}
