package com.ticketlock.reservation.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Reconciles expired persisted holds before Spring Boot reports the app ready. */
@Component
public class ReservationRecoveryRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ReservationRecoveryRunner.class);
    private final ReservationRecoveryState state;
    private final ReservationLifecycleService lifecycle;

    public ReservationRecoveryRunner(ReservationRecoveryState state, ReservationLifecycleService lifecycle) {
        this.state = state;
        this.lifecycle = lifecycle;
    }

    @Override
    public void run(ApplicationArguments args) {
        recover();
    }

    /** Re-run at startup or in a recovery test. A failure keeps commands closed. */
    public void recover() {
        state.beginRecovery();
        log.info("Reconciling persisted reservations before accepting commands");
        int expired = lifecycle.expireDueForRecovery();
        state.completeRecovery();
        log.info("Reservation recovery complete; expired {} holds", expired);
    }
}
