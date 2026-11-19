package ru.mirea.payment.port;

public record HoldResult(String providerPaymentId, boolean held, String declineReason) {}
