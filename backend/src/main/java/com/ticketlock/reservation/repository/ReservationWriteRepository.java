package com.ticketlock.reservation.repository;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** SQL operations join the transaction controlled by the calling service. */
@Repository
public class ReservationWriteRepository {
    private final JdbcTemplate jdbc;
    public ReservationWriteRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Seat(UUID id, String status, Long amount, String currency) { }
    public record Reservation(UUID showId, UUID ownerId, String status, long version, Instant expiresAt) { }
    public record Candidate(UUID id, long version) { }

    public Optional<String> lockShowStatus(UUID showId) {
        return jdbc.query("SELECT status FROM shows WHERE id = ? FOR UPDATE", (rs, row) -> rs.getString(1), showId).stream().findFirst();
    }
    public void lockShow(UUID showId) {
        jdbc.queryForObject("SELECT id FROM shows WHERE id=? FOR UPDATE", UUID.class, showId);
    }
    public List<Seat> lockSeats(UUID showId, List<UUID> ids) {
        return jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "SELECT id, status, price_amount, currency FROM show_seats " +
                    "WHERE show_id = ? AND id = ANY(?) ORDER BY id FOR UPDATE");
            statement.setObject(1, showId);
            statement.setArray(2, connection.createArrayOf("uuid", ids.toArray()));
            return statement;
        }, (rs, row) -> new Seat(rs.getObject(1, UUID.class), rs.getString(2), (Long) rs.getObject(3), rs.getString(4)));
    }
    public void insertReservation(UUID id, UUID showId, UUID ownerId, Instant now, Instant expiresAt, String currency, long total) {
        jdbc.update("""
                INSERT INTO reservations (id, show_id, owner_id, created_at, expires_at, currency, total_amount)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, showId, ownerId, Timestamp.from(now), Timestamp.from(expiresAt), currency, total);
    }
    public int insertSeats(UUID reservationId, UUID showId, List<UUID> ids) {
        return jdbc.update(connection -> {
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
    }
    public int holdSeats(UUID reservationId, UUID showId, List<UUID> ids, Instant expiresAt) {
        return jdbc.update(connection -> {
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
    }
    public void incrementSeatMapVersion(UUID showId) {
        jdbc.update("UPDATE shows SET seat_map_version=seat_map_version+1 WHERE id=?", showId);
    }
    public Optional<UUID> findShowId(UUID id) {
        return jdbc.query("SELECT show_id FROM reservations WHERE id=?", (rs, row) -> rs.getObject(1, UUID.class), id).stream().findFirst();
    }
    public Optional<Reservation> lockReservation(UUID id) {
        return jdbc.query("SELECT show_id, owner_id, status, version, expires_at FROM reservations WHERE id=? FOR UPDATE",
                (rs, row) -> new Reservation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getLong(4), rs.getTimestamp(5).toInstant()), id).stream().findFirst();
    }
    public int countSeats(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM reservation_seats WHERE reservation_id=?", Integer.class, id);
    }
    public int transitionSeats(UUID id, UUID showId, String target, UUID targetReservationId) {
        return jdbc.update("""
                UPDATE show_seats SET status=?, reservation_id=?, hold_expires_at=NULL, version=version+1
                WHERE show_id=? AND status='HELD' AND reservation_id=?
                  AND id IN (SELECT show_seat_id FROM reservation_seats WHERE reservation_id=?)
                """, target, targetReservationId, showId, id, id);
    }
    public int transitionReservation(UUID id, long version, String target) {
        return jdbc.update("UPDATE reservations SET status=?, version=version+1 WHERE id=? AND status='HELD' AND version=?",
                target, id, version);
    }
    public List<Candidate> findDue(Instant now, int limit) {
        return jdbc.query("""
                SELECT id, version FROM reservations WHERE status='HELD' AND expires_at <= ?
                ORDER BY expires_at, id LIMIT ?
                """, (rs, row) -> new Candidate(rs.getObject(1, UUID.class), rs.getLong(2)), Timestamp.from(now), limit);
    }
}
