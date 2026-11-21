package ru.mirea.payment.app;

import ru.mirea.payment.domain.Money;
import ru.mirea.payment.domain.OperationType;
import ru.mirea.payment.domain.Payment;
import ru.mirea.payment.domain.PaymentOperation;
import ru.mirea.payment.domain.TransactionStatus;
import ru.mirea.payment.error.ConflictException;
import ru.mirea.payment.error.DomainRuleException;
import ru.mirea.payment.error.ExternalServiceException;
import ru.mirea.payment.error.NotAtProviderException;
import ru.mirea.payment.error.ProviderRejectedException;
import ru.mirea.payment.error.ValidationException;
import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.OpenOperations;
import ru.mirea.payment.port.OperationPlan;
import ru.mirea.payment.port.PaymentHistory;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.PaymentRepository;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.StartedOperation;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Сценарии платёжных операций и денежной истории заказа (PAY-1..4, PAY-6).
 *
 * Все операции выполняются полиморфно через иерархию {@link PaymentOperation}.
 */
public final class PaymentOperationsService {
    private static final int MAX_KEY_LENGTH = 100;
    private static final Pattern UUID_RE = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
            Pattern.CASE_INSENSITIVE
    );

    private final PaymentRepository repository;
    private final PaymentProvider provider;
    private final long inFlightMs;
    private final Clock clock;

    public PaymentOperationsService(
            PaymentRepository repository,
            PaymentProvider provider,
            long inFlightMs,
            Clock clock
    ) {
        this.repository = repository;
        this.provider = provider;
        this.inFlightMs = inFlightMs;
        this.clock = clock;
    }

    public Map<String, Object> authorize(Map<String, Object> body) {
        String orderId = requireOrderId(body);
        String key = requireKey(body);
        String customerId = stringField(body, "customerId");
        if (!isUuid(customerId)) {
            throw new ValidationException("customerId: нужен идентификатор клиента");
        }
        if (!"RUB".equals(body.get("currency"))) {
            throw new ValidationException("currency: поддерживаются только рубли");
        }
        Money amount = requireMoney(body);
        StartedOperation started = repository.startAuthorization(
                orderId, customerId, amount.kopecks(), key, CorrelationContext.current()
        );
        ensureSameOperation(started, OperationType.AUTHORIZE, orderId, amount.kopecks());
        return settle(started);
    }

    public Map<String, Object> capture(Map<String, Object> body) {
        String orderId = requireOrderId(body);
        String key = requireKey(body);
        StartedOperation started = startNext(orderId, key, Payment::planCapture);
        if (started.transaction() == null) {
            throw new DomainRuleException("по заказу нет платежа для списания");
        }
        ensureSameOperation(started, OperationType.CAPTURE, orderId, null);
        return settle(started);
    }

    public Map<String, Object> voidPayment(Map<String, Object> body) {
        String orderId = requireOrderId(body);
        String key = requireKey(body);
        StartedOperation started = startNext(orderId, key, Payment::planVoid);
        if (started.transaction() == null) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("paymentId", started.payment() != null ? started.payment().id() : null);
            res.put("voided", false);
            return res;
        }
        ensureSameOperation(started, OperationType.VOID, orderId, null);
        return settle(started);
    }

    public Map<String, Object> refund(Map<String, Object> body) {
        String orderId = requireOrderId(body);
        String key = requireKey(body);
        Money amount = requireMoney(body);
        StartedOperation started = startNext(orderId, key, p -> p.planRefund(amount));
        if (started.transaction() == null) {
            throw new DomainRuleException("по заказу нет платежа для возврата");
        }
        ensureSameOperation(started, OperationType.REFUND, orderId, amount.kopecks());
        return settle(started);
    }

    public boolean reconcile(StartedOperation started) {
        TransactionRecord tx = started.transaction();
        return CorrelationContext.runWith(tx.correlationId(), () -> {
            if (tx.type() == OperationType.AUTHORIZE) {
                try {
                    settle(started);
                } catch (DomainRuleException ignored) {
                    // Бизнес-отказ уже зафиксирован; сбои связи пробрасываются наверх.
                }
                return true;
            }
            ProviderPaymentStatus status = statusOf(started.payment());
            return closeIfHappened(tx, status);
        });
    }

    public Map<String, Object> historyOfOrder(String orderId) {
        if (!isUuid(orderId)) {
            throw new ValidationException("orderId: нужен идентификатор заказа");
        }
        PaymentHistory history = repository.history(orderId);
        List<Map<String, Object>> pays = history.payments().stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("status", p.status().name());
            m.put("amount", p.amount());
            m.put("refundedAmount", p.refundedAmount());
            m.put("authorizedAt", IsoDates.format(p.authorizedAt()));
            m.put("capturedAt", IsoDates.format(p.capturedAt()));
            return m;
        }).toList();
        List<Map<String, Object>> txs = history.transactions().stream().map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("paymentId", t.paymentId());
            m.put("type", t.type().name());
            m.put("amount", t.amount());
            m.put("status", t.status().name());
            m.put("idempotencyKey", t.idempotencyKey());
            m.put("errorCode", t.errorCode());
            m.put("createdAt", IsoDates.format(t.createdAt()));
            m.put("finishedAt", IsoDates.format(t.finishedAt()));
            return m;
        }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderId", orderId);
        out.put("payments", pays);
        out.put("transactions", txs);
        return out;
    }

    private StartedOperation startNext(String orderId, String key, Function<Payment, OperationPlan> planner) {
        OpenOperations open = repository.openOperations(orderId);
        if (open != null) {
            List<TransactionRecord> stale = open.transactions().stream()
                    .filter(t -> !key.equals(t.idempotencyKey()))
                    .toList();
            if (!stale.isEmpty()) {
                closeSuperseded(open.payment(), stale);
            }
        }
        return repository.startOperation(orderId, key, CorrelationContext.current(), planner);
    }

    private void closeSuperseded(Payment payment, List<TransactionRecord> stale) {
        List<TransactionRecord> closable = stale.stream()
                .filter(t -> t.type() != OperationType.AUTHORIZE)
                .toList();
        if (closable.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        for (TransactionRecord tx : closable) {
            if (Duration.between(tx.createdAt(), now).toMillis() < inFlightMs) {
                throw new ExternalServiceException(
                        "предыдущая операция по платежу ещё выполняется — повторите",
                        Map.of("paymentId", payment.id())
                );
            }
        }
        ProviderPaymentStatus status = statusOf(payment);
        for (TransactionRecord tx : closable) {
            if (!closeIfHappened(tx, status)) {
                repository.finish(tx.id(), (p, t) -> new Completion(
                        TransactionStatus.FAILED,
                        Map.of("rejected", "операция не выполнена провайдером и заменена более новой"),
                        null,
                        "SUPERSEDED",
                        List.of()
                ));
            }
        }
    }

    private boolean closeIfHappened(TransactionRecord tx, ProviderPaymentStatus status) {
        PaymentOperation op = PaymentOperation.forType(tx.type());
        try {
            repository.finish(tx.id(), (current, currentTx) -> {
                if (!op.happenedAtProvider(current, currentTx, status)) {
                    throw new NotAtProviderException();
                }
                return op.applyOutcome(current, currentTx, PaymentOperation.ProviderOutcome.ok(null), clock.instant());
            });
            return true;
        } catch (NotAtProviderException ignored) {
            return false;
        }
    }

    private ProviderPaymentStatus statusOf(Payment payment) {
        if (payment.providerPaymentId() == null) {
            throw new ExternalServiceException(
                    "состояние платежа у провайдера неизвестно",
                    Map.of("paymentId", payment.id())
            );
        }
        return provider.status(payment.providerPaymentId());
    }

    private Map<String, Object> settle(StartedOperation started) {
        TransactionRecord tx = started.transaction();
        if (tx.status() != TransactionStatus.PENDING) {
            return replay(tx);
        }
        PaymentOperation op = PaymentOperation.forType(tx.type());
        TransactionRecord finished;
        try {
            PaymentOperation.ProviderOutcome outcome = op.executeAtProvider(provider, started.payment(), tx);
            finished = repository.finish(tx.id(), (current, currentTx) ->
                    op.applyOutcome(current, currentTx, outcome, clock.instant())
            );
        } catch (ProviderRejectedException rejected) {
            finished = repository.finish(tx.id(), (current, currentTx) -> new Completion(
                    TransactionStatus.FAILED,
                    Map.of("rejected", "провайдер отклонил операцию: " + rejected.getMessage()),
                    null,
                    rejected.code(),
                    List.of(PaymentEvents.INSTANCE.failed(current, currentTx.type(), rejected.getMessage(), clock.instant()))
            ));
        }
        return replay(finished);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> replay(TransactionRecord tx) {
        Map<String, Object> outcome = tx.outcome();
        if (outcome == null) {
            throw new ConflictException(
                    "операция с этим ключом ещё выполняется — повторите позже",
                    Map.of("idempotencyKey", tx.idempotencyKey())
            );
        }
        if (outcome.containsKey("rejected")) {
            throw new DomainRuleException(String.valueOf(outcome.get("rejected")), Map.of("operation", tx.type().name()));
        }
        return (Map<String, Object>) outcome.get("result");
    }

    private static void ensureSameOperation(StartedOperation started, OperationType expected, String orderId, Long amount) {
        TransactionRecord tx = started.transaction();
        if (tx.type() != expected
                || !orderId.equals(started.payment().orderId())
                || (amount != null && tx.amount() != amount)) {
            throw new ConflictException(
                    "ключ идемпотентности уже использован для другой операции",
                    Map.of("idempotencyKey", tx.idempotencyKey())
            );
        }
    }

    private static String requireOrderId(Map<String, Object> body) {
        String id = stringField(body, "orderId");
        if (!isUuid(id)) {
            throw new ValidationException("orderId: нужен идентификатор заказа");
        }
        return id;
    }

    private static String requireKey(Map<String, Object> body) {
        String key = stringField(body, "idempotencyKey");
        if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
            throw new ValidationException("idempotencyKey: нужна строка до " + MAX_KEY_LENGTH + " символов");
        }
        return key;
    }

    private static Money requireMoney(Map<String, Object> body) {
        Object raw = body != null ? body.get("amount") : null;
        if (raw instanceof Integer i) {
            return Money.of(i);
        }
        if (raw instanceof Long l) {
            return Money.of(l);
        }
        throw new DomainRuleException("amount: сумма должна быть целым положительным числом копеек");
    }

    private static String stringField(Map<String, Object> body, String field) {
        Object val = body != null ? body.get(field) : null;
        return val instanceof String s ? s : null;
    }

    private static boolean isUuid(String value) {
        return value != null && UUID_RE.matcher(value).matches();
    }
}
