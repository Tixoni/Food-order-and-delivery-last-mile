package ru.mirea.payment.domain;

public enum PaymentStatus {
    PENDING("ожидает холда"),
    AUTHORIZED("захолдирован"),
    CAPTURED("списан"),
    PARTIALLY_REFUNDED("частично возвращён"),
    REFUNDED("возвращён"),
    DECLINED("отклонён"),
    VOIDED("холд снят");

    private final String label;

    PaymentStatus(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public boolean isCapturedFamily() {
        return this == CAPTURED || this == PARTIALLY_REFUNDED || this == REFUNDED;
    }
}
