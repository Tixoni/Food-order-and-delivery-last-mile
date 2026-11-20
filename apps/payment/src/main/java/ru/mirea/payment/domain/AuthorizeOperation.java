package ru.mirea.payment.domain;

import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.HoldRequest;
import ru.mirea.payment.port.HoldResult;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AuthorizeOperation extends PaymentOperation {
    public static final AuthorizeOperation INSTANCE = new AuthorizeOperation();

    private AuthorizeOperation() {}

    @Override
    public OperationType type() {
        return OperationType.AUTHORIZE;
    }

    @Override
    public ProviderOutcome executeAtProvider(PaymentProvider provider, Payment payment, TransactionRecord tx) {
        HoldResult hold = provider.hold(new HoldRequest(payment.orderId(), tx.amount(), "RUB", tx.idempotencyKey()));
        return new ProviderOutcome(hold.held(), hold.providerPaymentId(), hold.declineReason());
    }

    @Override
    public Completion applyOutcome(Payment payment, TransactionRecord tx, ProviderOutcome outcome, Instant at) {
        if (outcome.held()) {
            payment.markAuthorized(outcome.providerRef(), at);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("paymentId", payment.id());
            body.put("status", "AUTHORIZED");
            return succeeded(body, List.of(events().authorized(payment, at)), outcome.providerRef());
        }
        String reason = outcome.declineReason() != null ? outcome.declineReason() : "банк отклонил операцию";
        payment.markDeclined(outcome.providerRef());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("paymentId", payment.id());
        body.put("status", "DECLINED");
        body.put("declineReason", reason);
        return failedDeclined(body, List.of(events().failed(payment, OperationType.AUTHORIZE, reason, at)), outcome.providerRef());
    }

    @Override
    public boolean happenedAtProvider(Payment payment, TransactionRecord tx, ProviderPaymentStatus status) {
        return false;
    }
}
