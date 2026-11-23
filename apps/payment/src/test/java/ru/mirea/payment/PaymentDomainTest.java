package ru.mirea.payment;

import org.junit.jupiter.api.Test;
import ru.mirea.payment.domain.AuthorizeOperation;
import ru.mirea.payment.domain.CaptureOperation;
import ru.mirea.payment.domain.Money;
import ru.mirea.payment.domain.OperationType;
import ru.mirea.payment.domain.Payment;
import ru.mirea.payment.domain.PaymentOperation;
import ru.mirea.payment.domain.PaymentStatus;
import ru.mirea.payment.domain.RefundOperation;
import ru.mirea.payment.domain.VoidOperation;
import ru.mirea.payment.error.DomainRuleException;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentDomainTest {

    @Test
    void moneyRoundtripAndValidation() {
        assertEquals("390.50", Money.of(39050).toProviderValue());
        assertEquals("0.05", Money.of(5).toProviderValue());
        assertEquals(39050L, Money.fromProviderValue("390.5"));
        assertEquals(100000L, Money.fromProviderValue("1000.00"));
        assertEquals(4200L, Money.fromProviderValue("42"));

        assertThrows(DomainRuleException.class, () -> Money.of(0));
        assertThrows(DomainRuleException.class, () -> Money.of(-50));
        assertThrows(DomainRuleException.class, () -> Money.fromProviderValue("10.123"));
        assertThrows(DomainRuleException.class, () -> Money.fromProviderValue("bad"));
    }

    @Test
    void paymentLifecycleAndRefundLimits() {
        Instant now = Instant.now();
        Payment p = Payment.open("p-1", "o-1", "c-1", Money.of(100_000));
        assertEquals(0L, p.refundable());
        assertNull(p.planVoid());

        p.markAuthorized("yk-1", now);
        assertEquals(PaymentStatus.AUTHORIZED, p.status());
        assertEquals(OperationType.CAPTURE, p.planCapture().type());

        p.markCaptured(now);
        assertEquals(PaymentStatus.CAPTURED, p.status());
        assertEquals(100_000L, p.refundable());
        assertThrows(DomainRuleException.class, p::planVoid);

        p.markRefunded(Money.of(30_000));
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, p.status());
        assertEquals(70_000L, p.refundable());
        assertThrows(DomainRuleException.class, () -> p.planRefund(Money.of(70_001)));

        p.markRefunded(Money.of(70_000));
        assertEquals(PaymentStatus.REFUNDED, p.status());
        assertEquals(0L, p.refundable());
    }

    @Test
    void polymorphicOperationHierarchyDispatch() {
        assertInstanceOf(AuthorizeOperation.class, PaymentOperation.forType(OperationType.AUTHORIZE));
        assertInstanceOf(CaptureOperation.class, PaymentOperation.forType(OperationType.CAPTURE));
        assertInstanceOf(VoidOperation.class, PaymentOperation.forType(OperationType.VOID));
        assertInstanceOf(RefundOperation.class, PaymentOperation.forType(OperationType.REFUND));
    }
}
