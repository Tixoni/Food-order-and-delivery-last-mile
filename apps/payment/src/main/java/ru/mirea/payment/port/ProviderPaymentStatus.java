package ru.mirea.payment.port;

public record ProviderPaymentStatus(String status, long refundedAmount) {}
