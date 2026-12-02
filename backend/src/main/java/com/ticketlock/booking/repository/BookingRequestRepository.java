package com.ticketlock.booking.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BookingRequestRepository {
    private final JdbcTemplate jdbc;

    public BookingRequestRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Stored(byte[] fingerprint, UUID bookingId, Integer errorStatus, String code, String message, String trace) { }

    public boolean tryLock(long key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, key));
    }

    public Optional<Stored> find(UUID owner, byte[] key) {
        return jdbc.query("SELECT fingerprint,booking_id,error_status,error_code,error_message,error_trace_id FROM booking_requests WHERE owner_id=? AND key_hash=?",
                (rs, n) -> new Stored(rs.getBytes(1), rs.getObject(2, UUID.class), (Integer) rs.getObject(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)), owner, key).stream().findFirst();
    }

    public void saveSuccess(UUID owner, byte[] key, byte[] fingerprint, UUID bookingId, Instant completedAt) {
        jdbc.update("INSERT INTO booking_requests(owner_id,key_hash,fingerprint,booking_id,completed_at) VALUES (?,?,?,?,?)",
                owner, key, fingerprint, bookingId, Timestamp.from(completedAt));
    }

    public void saveFailure(UUID owner, byte[] key, byte[] fingerprint, int status, String code, String message,
            String trace, Instant completedAt) {
        jdbc.update("INSERT INTO booking_requests(owner_id,key_hash,fingerprint,error_status,error_code,error_message,error_trace_id,completed_at) VALUES (?,?,?,?,?,?,?,?)",
                owner, key, fingerprint, status, code, message, trace, Timestamp.from(completedAt));
    }
}
