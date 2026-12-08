package com.ticketlock.reservation.service;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import com.ticketlock.reservation.repository.ReservationReadRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OwnedReservationService {
    private final ReservationReadRepository reservations;
    private final ReservationLifecycleService lifecycle;

    public OwnedReservationService(ReservationReadRepository reservations, ReservationLifecycleService lifecycle) {
        this.reservations = reservations;
        this.lifecycle = lifecycle;
    }

    public record Money(long amount, String currency) { }
    public record Seat(UUID showSeatId, Money price) { }
    public record Detail(UUID id, UUID showId, String status, long version, Instant expiresAt,
                         List<Seat> seats, Money total) { }

    @Transactional(readOnly = true)
    public Detail get(UUID owner, UUID id) {
        requireOwner(owner);
        var reservation = reservations.findHeader(id)
                .orElseThrow(() -> new NoSuchElementException("Reservation not found"));
        if (!owner.equals(reservation.ownerId())) {
            throw new AccessDeniedException("Reservation ownership required");
        }
        List<Seat> seats = reservations.findSeats(id).stream()
                .map(seat -> new Seat(seat.showSeatId(), new Money(seat.priceAmount(), seat.currency())))
                .toList();
        String status = reservation.status().equals("RELEASED") ? "CANCELLED" : reservation.status();
        return new Detail(id, reservation.showId(), status, reservation.version(), reservation.expiresAt(), seats,
                new Money(reservation.totalAmount(), reservation.currency()));
    }

    public ReservationLifecycleService.Result cancel(UUID owner, UUID id, long version) {
        requireOwner(owner);
        var result = lifecycle.releaseOwned(id, version, owner);
        if (result == ReservationLifecycleService.Result.FORBIDDEN) {
            throw new AccessDeniedException("Reservation ownership required");
        }
        if (result == ReservationLifecycleService.Result.NOT_FOUND) {
            throw new NoSuchElementException("Reservation not found");
        }
        return result;
    }

    private void requireOwner(UUID owner) {
        if (owner == null) throw new IllegalArgumentException("Owner ID is required");
    }
}
