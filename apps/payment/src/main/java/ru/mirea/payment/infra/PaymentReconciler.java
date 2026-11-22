package ru.mirea.payment.infra;

import ru.mirea.payment.app.PaymentOperationsService;
import ru.mirea.payment.app.StructuredLogger;
import ru.mirea.payment.port.PaymentRepository;
import ru.mirea.payment.port.StartedOperation;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Фоновый планировщик: публикация Outbox и сверка зависших платёжных операций. */
public final class PaymentReconciler implements AutoCloseable {
    private final PaymentRepository repository;
    private final PaymentOperationsService service;
    private final OutboxRelay outboxRelay;
    private final long outboxIntervalMs;
    private final long reconcileIntervalMs;
    private final long reconcileAfterMs;
    private final long reconcileWindowMs;
    private final int reconcileBatchSize;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final StructuredLogger logger = new StructuredLogger("reconciler");

    public PaymentReconciler(
            PaymentRepository repository,
            PaymentOperationsService service,
            OutboxRelay outboxRelay,
            long outboxIntervalMs,
            long reconcileIntervalMs,
            long reconcileAfterMs,
            long reconcileWindowMs,
            int reconcileBatchSize
    ) {
        this.repository = repository;
        this.service = service;
        this.outboxRelay = outboxRelay;
        this.outboxIntervalMs = outboxIntervalMs;
        this.reconcileIntervalMs = reconcileIntervalMs;
        this.reconcileAfterMs = reconcileAfterMs;
        this.reconcileWindowMs = reconcileWindowMs;
        this.reconcileBatchSize = reconcileBatchSize;
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(this::runOutbox, outboxIntervalMs, outboxIntervalMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::runReconcile, reconcileIntervalMs, reconcileIntervalMs, TimeUnit.MILLISECONDS);
    }

    private void runOutbox() {
        try {
            outboxRelay.publishBatch();
        } catch (Exception ex) {
            logger.warn("ошибка публикации outbox", Map.of("error", String.valueOf(ex.getMessage())));
        }
    }

    public int runReconcile() {
        int settled = 0;
        try {
            List<StartedOperation> pending = repository.pending(reconcileAfterMs, reconcileWindowMs, reconcileBatchSize);
            for (StartedOperation op : pending) {
                try {
                    if (service.reconcile(op)) {
                        settled += 1;
                        logger.info("незавершённая операция сверена с провайдером и закрыта", Map.of(
                                "transactionId", op.transaction().id(),
                                "type", op.transaction().type().name()
                        ));
                    }
                } catch (Exception ex) {
                    logger.warn("сверка операции не удалась", Map.of(
                            "transactionId", op.transaction().id(),
                            "type", op.transaction().type().name(),
                            "error", String.valueOf(ex.getMessage())
                    ));
                }
            }
        } catch (Exception ex) {
            logger.warn("сверка не выполнена", Map.of("error", String.valueOf(ex.getMessage())));
        }
        return settled;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
