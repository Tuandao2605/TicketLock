package com.ticketlock.reservation.api;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Reservation's application API for booking creation. Caller owns the transaction. */
public interface ReservationBookingAccess {
    record LockedReservation(UUID ownerId, String status, Instant expiresAt) { }

    /** Fails closed until Reservation has reconciled durable state during startup. */
    void requireReady();

    /** Locks the show first and then the reservation using the inventory writer lock order. */
    Optional<LockedReservation> lockForBooking(UUID reservationId);
}
