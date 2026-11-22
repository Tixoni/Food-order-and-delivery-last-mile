package ru.mirea.payment.infra;

import ru.mirea.payment.app.StructuredLogger;
import ru.mirea.payment.error.AppException;
import ru.mirea.payment.error.CircuitOpenException;

import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Размыкатель цепи (Circuit Breaker): CLOSED → OPEN → HALF_OPEN → CLOSED. */
public final class CircuitBreaker {
    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final String name;
    private final int failureThreshold;
    private final long openDurationMs;
    private final LongSupplier clockMs;
    private final StructuredLogger logger = new StructuredLogger("breaker");

    private State state = State.CLOSED;
    private int failures = 0;
    private long openedAtMs = 0L;
    private boolean halfOpenInFlight = false;

    public CircuitBreaker(String name, int failureThreshold, long openDurationMs, LongSupplier clockMs) {
        this.name = name;
        this.failureThreshold = failureThreshold;
        this.openDurationMs = openDurationMs;
        this.clockMs = clockMs;
    }

    public synchronized State currentState() {
        refreshState();
        return state;
    }

    public <T> T execute(Supplier<T> action) {
        synchronized (this) {
            refreshState();
            if (state == State.OPEN) {
                throw new CircuitOpenException(name);
            }
            if (state == State.HALF_OPEN) {
                if (halfOpenInFlight) {
                    throw new CircuitOpenException(name);
                }
                halfOpenInFlight = true;
            }
        }

        try {
            T result = action.get();
            onSuccess();
            return result;
        } catch (RuntimeException ex) {
            boolean dependencyFailure = ex instanceof AppException app && app.isDependencyFailure();
            if (dependencyFailure) {
                onFailure();
            } else {
                onNonDependencyError();
            }
            throw ex;
        }
    }

    private void refreshState() {
        if (state == State.OPEN && (clockMs.getAsLong() - openedAtMs) >= openDurationMs) {
            state = State.HALF_OPEN;
            halfOpenInFlight = false;
            logger.warn("состояние размыкателя провайдера изменилось", Map.of("state", state.name()));
        }
    }

    private synchronized void onSuccess() {
        if (state != State.CLOSED) {
            logger.warn("состояние размыкателя провайдера изменилось", Map.of("state", State.CLOSED.name()));
        }
        state = State.CLOSED;
        failures = 0;
        halfOpenInFlight = false;
    }

    private synchronized void onNonDependencyError() {
        if (state == State.HALF_OPEN) {
            state = State.CLOSED;
            failures = 0;
            halfOpenInFlight = false;
            logger.warn("состояние размыкателя провайдера изменилось", Map.of("state", state.name()));
        }
    }

    private synchronized void onFailure() {
        if (state == State.HALF_OPEN) {
            state = State.OPEN;
            openedAtMs = clockMs.getAsLong();
            halfOpenInFlight = false;
            logger.warn("состояние размыкателя провайдера изменилось", Map.of("state", state.name()));
            return;
        }
        failures += 1;
        if (failures >= failureThreshold) {
            state = State.OPEN;
            openedAtMs = clockMs.getAsLong();
            logger.warn("состояние размыкателя провайдера изменилось", Map.of("state", state.name()));
        }
    }
}
