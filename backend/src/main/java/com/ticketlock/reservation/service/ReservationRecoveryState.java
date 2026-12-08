package com.ticketlock.reservation.service;

import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/** Keeps reservation commands closed until durable state has been reconciled. */
@Component
public class ReservationRecoveryState {
    private final AtomicBoolean ready = new AtomicBoolean(false);

    public boolean isReady() {
        return ready.get();
    }

    public void beginRecovery() {
        ready.set(false);
    }

    public void completeRecovery() {
        ready.set(true);
    }

    public void requireReady() {
        if (!isReady()) {
            throw new RecoveryInProgressException();
        }
    }

    public static final class RecoveryInProgressException extends RuntimeException {
        public RecoveryInProgressException() {
            super("Reservation recovery is in progress");
        }
    }
}
