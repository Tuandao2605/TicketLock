package com.ticketlock.reservation.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationReadRepository {
    private final JdbcTemplate jdbc;

    public ReservationReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Header(UUID ownerId, UUID showId, String status, long version, Instant expiresAt,
                         long totalAmount, String currency) { }
    public record Seat(UUID showSeatId, long priceAmount, String currency) { }

    public Optional<Header> findHeader(UUID id) {
        return jdbc.query("SELECT owner_id,show_id,status,version,expires_at,total_amount,currency FROM reservations WHERE id=?",
                (rs, row) -> new Header(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getLong(4), rs.getTimestamp(5).toInstant(), rs.getLong(6), rs.getString(7)), id)
                .stream().findFirst();
    }

    public List<Seat> findSeats(UUID reservationId) {
        return jdbc.query("SELECT show_seat_id,price_amount,currency FROM reservation_seats WHERE reservation_id=? ORDER BY show_seat_id",
                (rs, row) -> new Seat(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3)), reservationId);
    }
}
