package ru.mirea.payment;

import org.junit.jupiter.api.Test;
import ru.mirea.payment.app.PaymentOperationsService;
import ru.mirea.payment.domain.Money;
import ru.mirea.payment.domain.OperationType;
import ru.mirea.payment.domain.Payment;
import ru.mirea.payment.domain.PaymentStatus;
import ru.mirea.payment.domain.TransactionStatus;
import ru.mirea.payment.error.ConflictException;
import ru.mirea.payment.error.ExternalServiceException;
import ru.mirea.payment.port.Completion;
import ru.mirea.payment.port.DomainEvent;
import ru.mirea.payment.port.HoldRequest;
import ru.mirea.payment.port.HoldResult;
import ru.mirea.payment.port.OpenOperations;
import ru.mirea.payment.port.OperationPlan;
import ru.mirea.payment.port.PaymentHistory;
import ru.mirea.payment.port.PaymentProvider;
import ru.mirea.payment.port.PaymentRepository;
import ru.mirea.payment.port.ProviderPaymentStatus;
import ru.mirea.payment.port.StartedOperation;
import ru.mirea.payment.port.TransactionRecord;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentOperationsTest {

    static final class InMemoryPaymentRepo implements PaymentRepository {
        final Map<String, Payment> payments = new LinkedHashMap<>();
        final Map<String, TransactionRecord> txs = new LinkedHashMap<>();
        final List<DomainEvent> outbox = new ArrayList<>();
        final AtomicReference<Instant> now;

        InMemoryPaymentRepo(AtomicReference<Instant> now) {
            this.now = now;
        }

        private StartedOperation byKey(String key) {
            for (TransactionRecord tx : txs.values()) {
                if (key.equals(tx.idempotencyKey())) {
                    return new StartedOperation(payments.get(tx.paymentId()).copy(), tx);
                }
            }
            return null;
        }

        @Override
        public StartedOperation startAuthorization(String orderId, String customerId, long amount, String key, String corrId) {
            StartedOperation known = byKey(key);
            if (known != null) return known;
            for (Payment p : payments.values()) {
                if (orderId.equals(p.orderId()) && p.status() != PaymentStatus.DECLINED && p.status() != PaymentStatus.VOIDED) {
                    throw new ConflictException("по заказу уже есть действующий платёж", Map.of("orderId", orderId));
                }
            }
            Payment p = Payment.open(UUID.randomUUID().toString(), orderId, customerId, Money.of(amount));
            payments.put(p.id(), p.copy());
            TransactionRecord tx = new TransactionRecord(
                    UUID.randomUUID().toString(), p.id(), OperationType.AUTHORIZE, amount,
                    TransactionStatus.PENDING, key, corrId, null, null, null, now.get(), null
            );
            txs.put(tx.id(), tx);
            return new StartedOperation(p.copy(), tx);
        }

        @Override
        public StartedOperation startOperation(String orderId, String key, String corrId, Function<Payment, OperationPlan> planner) {
            StartedOperation known = byKey(key);
            if (known != null) return known;
            Payment latest = null;
            for (Payment p : payments.values()) {
                if (orderId.equals(p.orderId())) latest = p;
            }
            if (latest == null) return new StartedOperation(null, null);
            Payment copy = latest.copy();
            OperationPlan plan = planner.apply(copy);
            if (plan == null) return new StartedOperation(copy, null);
            TransactionRecord tx = new TransactionRecord(
                    UUID.randomUUID().toString(), copy.id(), plan.type(), plan.amount(),
                    TransactionStatus.PENDING, key, corrId, null, null, null, now.get(), null
            );
            txs.put(tx.id(), tx);
            return new StartedOperation(copy, tx);
        }

        @Override
        public TransactionRecord finish(String transactionId, BiFunction<Payment, TransactionRecord, Completion> completer) {
            TransactionRecord current = txs.get(transactionId);
            if (current.status() != TransactionStatus.PENDING) return current;
            Payment p = payments.get(current.paymentId()).copy();
            Completion c = completer.apply(p, current);
            p.bumpVersion();
            payments.put(p.id(), p);
            TransactionRecord finished = new TransactionRecord(
                    current.id(), current.paymentId(), current.type(), current.amount(),
                    c.status(), current.idempotencyKey(), current.correlationId(),
                    c.outcome(), c.providerRef(), c.errorCode(), current.createdAt(), now.get()
            );
            txs.put(finished.id(), finished);
            outbox.addAll(c.events());
            return finished;
        }

        @Override
        public OpenOperations openOperations(String orderId) {
            Payment latest = null;
            for (Payment p : payments.values()) {
                if (orderId.equals(p.orderId())) latest = p;
            }
            if (latest == null) return null;
            String pid = latest.id();
            List<TransactionRecord> pending = txs.values().stream()
                    .filter(t -> pid.equals(t.paymentId()) && t.status() == TransactionStatus.PENDING)
                    .toList();
            return new OpenOperations(latest.copy(), pending);
        }

        @Override
        public List<StartedOperation> pending(long olderThanMs, long youngerThanMs, int limit) {
            return List.of();
        }

        @Override
        public PaymentHistory history(String orderId) {
            List<Payment> ps = payments.values().stream().filter(p -> orderId.equals(p.orderId())).map(Payment::copy).toList();
            List<String> pids = ps.stream().map(Payment::id).toList();
            List<TransactionRecord> ts = txs.values().stream().filter(t -> pids.contains(t.paymentId())).toList();
            return new PaymentHistory(ps, ts);
        }

        @Override
        public Map<String, Object> readiness() {
            return Map.of("status", "ok", "ms", 1);
        }
    }

    static Clock mutableClock(AtomicReference<Instant> now) {
        return new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
    }

    @Test
    void idempotentAuthorizeAndConflictOnChangedAmount() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryPaymentRepo repo = new InMemoryPaymentRepo(now);
        AtomicInteger holdCalls = new AtomicInteger();
        PaymentProvider provider = new PaymentProvider() {
            @Override public HoldResult hold(HoldRequest req) { holdCalls.incrementAndGet(); return new HoldResult("yk-1", true, null); }
            @Override public void capture(String id, long amt, String key) {}
            @Override public void cancel(String id, String key) {}
            @Override public String refund(String id, long amt, String key) { return "ref-1"; }
            @Override public ProviderPaymentStatus status(String id) { return new ProviderPaymentStatus("succeeded", 0); }
        };
        PaymentOperationsService svc = new PaymentOperationsService(repo, provider, 5_000, mutableClock(now));
        String oid = UUID.randomUUID().toString();
        String cid = UUID.randomUUID().toString();
        Map<String, Object> req = Map.of("orderId", oid, "customerId", cid, "amount", 50_000, "currency", "RUB", "idempotencyKey", "k1");

        Map<String, Object> r1 = svc.authorize(req);
        Map<String, Object> r2 = svc.authorize(req);
        assertEquals(r1, r2);
        assertEquals("AUTHORIZED", r1.get("status"));
        assertEquals(1, holdCalls.get());
        assertEquals(1, repo.outbox.size());
        assertEquals("PaymentAuthorized", repo.outbox.get(0).eventType());

        Map<String, Object> diff = Map.of("orderId", oid, "customerId", cid, "amount", 60_000, "currency", "RUB", "idempotencyKey", "k1");
        assertThrows(ConflictException.class, () -> svc.authorize(diff));
    }

    @Test
    void twoAbandonedRefundsDoNotDoubleCountSingleProviderRefund() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-06T12:00:00Z"));
        InMemoryPaymentRepo repo = new InMemoryPaymentRepo(now);
        AtomicBoolean failRefund = new AtomicBoolean(true);
        PaymentProvider provider = new PaymentProvider() {
            @Override public HoldResult hold(HoldRequest req) { return new HoldResult("yk-1", true, null); }
            @Override public void capture(String id, long amt, String key) {}
            @Override public void cancel(String id, String key) {}
            @Override public String refund(String id, long amt, String key) {
                if (failRefund.get()) throw new ExternalServiceException("lost", Map.of());
                return "ref-" + key;
            }
            @Override public ProviderPaymentStatus status(String id) { return new ProviderPaymentStatus("succeeded", 30_000); }
        };
        PaymentOperationsService svc = new PaymentOperationsService(repo, provider, 5_000, mutableClock(now));
        String oid = UUID.randomUUID().toString();
        String cid = UUID.randomUUID().toString();

        svc.authorize(Map.of("orderId", oid, "customerId", cid, "amount", 100_000, "currency", "RUB", "idempotencyKey", "a1"));
        svc.capture(Map.of("orderId", oid, "idempotencyKey", "c1"));
        assertThrows(ExternalServiceException.class, () ->
                svc.refund(Map.of("orderId", oid, "idempotencyKey", "r1", "amount", 30_000)));

        String pid = repo.payments.keySet().iterator().next();
        TransactionRecord abandoned2 = new TransactionRecord(
                UUID.randomUUID().toString(), pid, OperationType.REFUND, 30_000,
                TransactionStatus.PENDING, "r2", "corr", null, null, null, now.get(), null
        );
        repo.txs.put(abandoned2.id(), abandoned2);

        now.set(now.get().plusSeconds(10));
        failRefund.set(false);
        Map<String, Object> res = svc.refund(Map.of("orderId", oid, "idempotencyKey", "r3", "amount", 20_000));
        assertEquals("PARTIALLY_REFUNDED", res.get("status"));
        assertEquals(50_000L, res.get("refundedTotal"));
        assertEquals(TransactionStatus.FAILED, repo.txs.get(abandoned2.id()).status());
        assertEquals("SUPERSEDED", repo.txs.get(abandoned2.id()).errorCode());
    }
}
