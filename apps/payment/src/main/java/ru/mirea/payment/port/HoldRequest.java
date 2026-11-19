package ru.mirea.payment.port;

public record HoldRequest(String orderId, long amount, String currency, String idempotencyKey) {}
