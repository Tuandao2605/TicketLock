package com.ticketlock.reservation.service;

import java.sql.Timestamp;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal only: the caller must supply an authenticated owner's UUID. */
@Service
public class ReservationService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final int maxSeats;
    private final long holdSeconds;

    public ReservationService(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock,
            @Value("${ticketlock.reservation.max-seats:6}") int maxSeats,
            @Value("${ticketlock.reservation.hold-seconds:600}") long holdSeconds) {
        if (maxSeats < 1 || maxSeats > 6 || holdSeconds < 1) throw new IllegalArgumentException("Invalid reservation configuration");
        this.jdbc = jdbc;
        this.clock = clock;
        this.maxSeats = maxSeats;
        this.holdSeconds = holdSeconds;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Hold hold(UUID showId, UUID ownerId, List<UUID> seatIds) {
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
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Transaction required");
        return createHold(showId, ownerId, ordered);
    }

    static class InvalidSeat extends IllegalArgumentException { InvalidSeat() { super("Seat does not belong to show"); } }
    static class Unavailable extends IllegalStateException { Unavailable() { super("Show or seat is not available"); } }

    private Hold createHold(UUID showId, UUID ownerId, List<UUID> ids) {
        var shows = jdbc.query("SELECT status FROM shows WHERE id = ? FOR UPDATE", (rs, row) -> rs.getString(1), showId);
        if (shows.size() != 1 || !shows.get(0).equals("PUBLISHED")) throw new Unavailable();
        var seats = jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, status, price_amount, currency FROM show_seats " +
                    "WHERE show_id = ? AND id = ANY(?) ORDER BY id FOR UPDATE");
            statement.setObject(1, showId);
            statement.setArray(2, connection.createArrayOf("uuid", ids.toArray()));
            return statement;
        }, (rs, row) -> new Seat(rs.getObject(1, UUID.class), rs.getString(2),
                (Long) rs.getObject(3), rs.getString(4)));
        if (seats.size() != ids.size()) throw new InvalidSeat();
        if (seats.stream().anyMatch(seat -> !seat.status().equals("AVAILABLE")
                || seat.amount() == null || seat.currency() == null))
            throw new Unavailable();
        String currency = seats.get(0).currency();
        if (seats.stream().anyMatch(s -> !currency.equals(s.currency()))) throw new IllegalStateException("Mixed currencies");
        long total = 0;
        for (Seat seat : seats) total = Math.addExact(total, seat.amount());
        UUID reservationId = UUID.randomUUID();
        long totalAmount = total;
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant expiresAt = now.plusSeconds(holdSeconds);
        jdbc.update("""
                INSERT INTO reservations (id, show_id, owner_id, created_at, expires_at, currency, total_amount)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, reservationId, showId, ownerId, Timestamp.from(now), Timestamp.from(expiresAt), currency, totalAmount);
        int inserted = jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO reservation_seats (reservation_id, show_id, show_seat_id, price_amount, currency)
                    SELECT ?, show_id, id, price_amount, currency FROM show_seats
                    WHERE show_id = ? AND id = ANY(?)
                    """);
            statement.setObject(1, reservationId);
            statement.setObject(2, showId);
            statement.setArray(3, connection.createArrayOf("uuid", ids.toArray()));
            return statement;
        });
        int updated = jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    UPDATE show_seats SET status='HELD', reservation_id=?, hold_expires_at=?, version=version+1
                    WHERE show_id=? AND id = ANY(?) AND status='AVAILABLE'
                    """);
            statement.setObject(1, reservationId);
            statement.setTimestamp(2, Timestamp.from(expiresAt));
            statement.setObject(3, showId);
            statement.setArray(4, connection.createArrayOf("uuid", ids.toArray()));
            return statement;
        });
        if (inserted != ids.size() || updated != ids.size()) throw new IllegalStateException("Seat selection changed");
        jdbc.update("UPDATE shows SET seat_map_version=seat_map_version+1 WHERE id=?", showId);
        return new Hold(reservationId, showId, ownerId, now, expiresAt, 0, currency, total,
                seats.stream().map(s -> new HeldSeat(s.id(), s.amount(), s.currency())).toList());
    }

    private record Seat(UUID id, String status, Long amount, String currency) { }
    public record HeldSeat(UUID showSeatId, long priceAmount, String currency) { }
    public record Hold(UUID id, UUID showId, UUID ownerId, Instant createdAt, Instant expiresAt, long version,
                       String currency, long totalAmount, List<HeldSeat> seats) { }
}
