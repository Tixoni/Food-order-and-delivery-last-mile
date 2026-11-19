package ru.mirea.payment.port;

import ru.mirea.payment.domain.Payment;

import java.util.List;

public record OpenOperations(Payment payment, List<TransactionRecord> transactions) {}
