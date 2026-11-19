package ru.mirea.payment.port;

import ru.mirea.payment.domain.OperationType;

public record OperationPlan(OperationType type, long amount) {}
