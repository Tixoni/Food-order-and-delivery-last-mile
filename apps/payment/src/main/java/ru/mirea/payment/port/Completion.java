package ru.mirea.payment.port;

import ru.mirea.payment.domain.TransactionStatus;

import java.util.List;
import java.util.Map;

public record Completion(
        TransactionStatus status,
        Map<String, Object> outcome,
        String providerRef,
        String errorCode,
        List<DomainEvent> events
) {}
