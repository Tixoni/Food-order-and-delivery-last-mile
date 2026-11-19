package ru.mirea.payment.port;

import ru.mirea.payment.domain.Payment;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Порт хранилища платежей, транзакций и исходящих событий Outbox. */
public interface PaymentRepository {
    StartedOperation startAuthorization(
            String orderId,
            String customerId,
            long amount,
            String idempotencyKey,
            String correlationId
    );

    StartedOperation startOperation(
            String orderId,
            String idempotencyKey,
            String correlationId,
            Function<Payment, OperationPlan> planner
    );

    TransactionRecord finish(
            String transactionId,
            BiFunction<Payment, TransactionRecord, Completion> completer
    );

    OpenOperations openOperations(String orderId);

    List<StartedOperation> pending(long olderThanMs, long youngerThanMs, int limit);

    PaymentHistory history(String orderId);

    Map<String, Object> readiness();
}
