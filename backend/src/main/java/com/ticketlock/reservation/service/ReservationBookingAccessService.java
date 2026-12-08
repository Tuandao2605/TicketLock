package com.ticketlock.reservation.service;

import com.ticketlock.reservation.api.ReservationBookingAccess;
import com.ticketlock.reservation.api.ReservationBookingAccess.LockedReservation;
import com.ticketlock.reservation.repository.ReservationWriteRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Implements Reservation's narrow booking API while preserving its lock order. */
@Service
public class ReservationBookingAccessService implements ReservationBookingAccess {
    private final ReservationWriteRepository reservations;
    private final ReservationRecoveryState recoveryState;

    public ReservationBookingAccessService(ReservationWriteRepository reservations,
            ReservationRecoveryState recoveryState) {
        this.reservations = reservations;
        this.recoveryState = recoveryState;
    }

    @Override
    public void requireReady() {
        recoveryState.requireReady();
    }

    @Override
    public Optional<LockedReservation> lockForBooking(UUID reservationId) {
        requireReady();
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Booking transaction required");
        }
        Optional<UUID> showId = reservations.findShowId(reservationId);
        if (showId.isEmpty()) return Optional.empty();
        reservations.lockShow(showId.get());
        return reservations.lockReservation(reservationId)
                .map(row -> new LockedReservation(row.ownerId(), row.status(), row.expiresAt()));
    }
}
