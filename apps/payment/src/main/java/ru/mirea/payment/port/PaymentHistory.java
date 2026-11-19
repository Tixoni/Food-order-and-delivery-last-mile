package ru.mirea.payment.port;

import ru.mirea.payment.domain.Payment;

import java.util.List;

public record PaymentHistory(List<Payment> payments, List<TransactionRecord> transactions) {}
