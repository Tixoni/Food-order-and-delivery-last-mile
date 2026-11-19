package ru.mirea.payment.port;

import ru.mirea.payment.domain.Payment;

public record StartedOperation(Payment payment, TransactionRecord transaction) {}
