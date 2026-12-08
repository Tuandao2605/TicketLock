package com.ticketlock.reservation.service;

import com.ticketlock.reservation.repository.ReservationWriteRepository;
import java.time.Instant;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal only: the caller must supply an authenticated owner's UUID. */
@Service
public class ReservationService {
    private final ReservationWriteRepository repository;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final int maxSeats;
    private final long holdSeconds;
    private final ReservationRecoveryState recoveryState;

    public ReservationService(ReservationWriteRepository repository, PlatformTransactionManager manager, Clock clock,
            @Value("${ticketlock.reservation.max-seats:6}") int maxSeats,
            @Value("${ticketlock.reservation.hold-seconds:600}") long holdSeconds,
            ReservationRecoveryState recoveryState) {
        if (maxSeats < 1 || maxSeats > 6 || holdSeconds < 1) throw new IllegalArgumentException("Invalid reservation configuration");
        this.repository = repository;
        this.clock = clock;
        this.maxSeats = maxSeats;
        this.holdSeconds = holdSeconds;
        this.recoveryState = recoveryState;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Hold hold(UUID showId, UUID ownerId, List<UUID> seatIds) {
        recoveryState.requireReady();
        List<UUID> ordered = validateSelection(showId, ownerId, seatIds);
        return transaction.execute(status -> createHold(showId, ownerId, ordered));
    }

    List<UUID> validateSelection(UUID showId, UUID ownerId, List<UUID> seatIds) {
        if (showId == null || ownerId == null || seatIds == null || seatIds.isEmpty()
                || seatIds.size() > maxSeats || seatIds.stream().anyMatch(java.util.Objects::isNull)
                || new HashSet<>(seatIds).size() != seatIds.size()) throw new IllegalArgumentException("Invalid seat selection");
        return seatIds.stream().sorted().toList();
    }

    Hold holdInTransaction(UUID showId, UUID ownerId, List<UUID> ordered) {
        recoveryState.requireReady();
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Transaction required");
        return createHold(showId, ownerId, ordered);
    }

    static class InvalidSeat extends IllegalArgumentException { InvalidSeat() { super("Seat does not belong to show"); } }
    static class Unavailable extends IllegalStateException { Unavailable() { super("Show or seat is not available"); } }

    private Hold createHold(UUID showId, UUID ownerId, List<UUID> ids) {
        if (!repository.lockShowStatus(showId).filter("PUBLISHED"::equals).isPresent()) throw new Unavailable();
        var seats = repository.lockSeats(showId, ids);
        if (seats.size() != ids.size()) throw new InvalidSeat();
        if (seats.stream().anyMatch(seat -> !seat.status().equals("AVAILABLE")
                || seat.amount() == null || seat.currency() == null))
            throw new Unavailable();
        String currency = seats.get(0).currency();
        if (seats.stream().anyMatch(s -> !currency.equals(s.currency()))) throw new IllegalStateException("Mixed currencies");
        long total = 0;
        for (var seat : seats) total = Math.addExact(total, seat.amount());
        UUID reservationId = UUID.randomUUID();
        long totalAmount = total;
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant expiresAt = now.plusSeconds(holdSeconds);
        repository.insertReservation(reservationId, showId, ownerId, now, expiresAt, currency, totalAmount);
        int inserted = repository.insertSeats(reservationId, showId, ids);
        int updated = repository.holdSeats(reservationId, showId, ids, expiresAt);
        if (inserted != ids.size() || updated != ids.size()) throw new IllegalStateException("Seat selection changed");
        repository.incrementSeatMapVersion(showId);
        return new Hold(reservationId, showId, ownerId, now, expiresAt, 0, currency, total,
                seats.stream().map(s -> new HeldSeat(s.id(), s.amount(), s.currency())).toList());
    }

    public record HeldSeat(UUID showSeatId, long priceAmount, String currency) { }
    public record Hold(UUID id, UUID showId, UUID ownerId, Instant createdAt, Instant expiresAt, long version,
                       String currency, long totalAmount, List<HeldSeat> seats) { }
}
