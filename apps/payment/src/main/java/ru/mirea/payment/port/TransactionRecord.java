package ru.mirea.payment.port;

import ru.mirea.payment.domain.OperationType;
import ru.mirea.payment.domain.TransactionStatus;

import java.time.Instant;
import java.util.Map;

public record TransactionRecord(
        String id,
        String paymentId,
        OperationType type,
        long amount,
        TransactionStatus status,
        String idempotencyKey,
        String correlationId,
        Map<String, Object> outcome,
        String providerRef,
        String errorCode,
        Instant createdAt,
        Instant finishedAt
) {}
