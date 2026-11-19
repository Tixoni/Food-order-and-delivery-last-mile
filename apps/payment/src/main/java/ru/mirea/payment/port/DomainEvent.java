package ru.mirea.payment.port;

import java.util.Map;

public record DomainEvent(
        String messageId,
        String eventType,
        int eventVersion,
        String aggregateType,
        String aggregateId,
        String occurredAt,
        String correlationId,
        Map<String, Object> payload
) {}
