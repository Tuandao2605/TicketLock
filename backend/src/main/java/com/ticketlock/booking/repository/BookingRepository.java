package com.ticketlock.booking.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BookingRepository {
    private static final String SELECT = """
            SELECT b.owner_id, b.id, b.reservation_id, r.status, r.expires_at, r.total_amount, r.currency
            FROM bookings b JOIN reservations r ON r.id = b.reservation_id
            """;
    private final JdbcTemplate jdbc;

    public BookingRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Row(UUID owner, UUID id, UUID reservation, String state, Instant expiry, long amount, String currency) { }

    public boolean existsForReservation(UUID reservationId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM bookings WHERE reservation_id=?", Integer.class, reservationId);
        return count != null && count > 0;
    }

    public void insert(UUID id, UUID reservationId, UUID owner, Instant createdAt) {
        jdbc.update("INSERT INTO bookings(id,reservation_id,owner_id,created_at) VALUES (?,?,?,?)",
                id, reservationId, owner, Timestamp.from(createdAt));
    }

    public Optional<Row> findById(UUID id) {
        return jdbc.query(SELECT + " WHERE b.id=?", (rs, n) -> map(rs), id).stream().findFirst();
    }

    public List<Row> findByOwner(UUID owner, int size, long offset) {
        return jdbc.query(SELECT + " WHERE b.owner_id=? ORDER BY b.created_at,b.id LIMIT ? OFFSET ?",
                (rs, n) -> map(rs), owner, size, offset);
    }

    public long countByOwner(UUID owner) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM bookings WHERE owner_id=?", Long.class, owner);
        return count == null ? 0 : count;
    }

    private Row map(ResultSet rs) throws SQLException {
        return new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getLong(6), rs.getString(7));
    }
}
