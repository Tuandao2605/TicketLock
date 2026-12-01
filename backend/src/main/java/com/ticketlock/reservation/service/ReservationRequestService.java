package com.ticketlock.reservation.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReservationRequestService {
    private final JdbcTemplate jdbc;
    private final ReservationService reservations;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public ReservationRequestService(JdbcTemplate jdbc, ReservationService reservations, Clock clock,
            PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.reservations = reservations;
        this.clock = clock;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Money(long amount, String currency) {
    }

    public record ReservedSeat(UUID showSeatId, Money price) {
    }

    public record Reservation(UUID id, UUID showId, String status, Instant expiresAt, List<ReservedSeat> seats,
            Money total) {
    }

    public record Error(String code, String message, String traceId) {
    }

    public record Outcome(String status, Reservation reservation, Error error, int httpStatus) {
    }

    private record Stored(byte[] fingerprint, UUID reservationId, Integer errorStatus, String errorCode,
            String errorMessage, String traceId) {
    }

    public Outcome create(UUID owner, String key, UUID show, List<UUID> ids, String traceId) {
        byte[] keyHash = keyHash(key);
        List<UUID> ordered = reservations.validateSelection(show, owner, ids);
        byte[] fingerprint = hash(
                (show + ":" + ordered.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",")))
                        .getBytes(StandardCharsets.UTF_8));
        return transaction.execute(status -> {
            if (!tryLock(owner, keyHash))
                return pending();
            Stored existing = find(owner, keyHash);
            if (existing != null) {
                if (!MessageDigest.isEqual(existing.fingerprint(), fingerprint))
                    return new Outcome("CONFLICT", null,
                            new Error("IDEMPOTENCY_KEY_REUSED", "Key đã được dùng cho yêu cầu khác.", traceId), 409);
                return result(existing);
            }
            try {
                ReservationService.Hold hold = reservations.holdInTransaction(show, owner, ordered);
                jdbc.update(
                        "INSERT INTO reservation_requests (owner_id,key_hash,fingerprint,reservation_id,completed_at) VALUES (?,?,?,?,?)",
                        owner, keyHash, fingerprint, hold.id(), Timestamp.from(clock.instant()));
                return new Outcome("COMPLETED", fromHold(hold), null, 201);
            } catch (ReservationService.InvalidSeat ex) {
                return saveFailure(owner, keyHash, fingerprint, 400, "INVALID_REQUEST", "Ghế không thuộc show.",
                        traceId);
            } catch (ReservationService.Unavailable ex) {
                return saveFailure(owner, keyHash, fingerprint, 409, "SEAT_UNAVAILABLE",
                        "Show hoặc ghế không còn khả dụng.", traceId);
            }
        });
    }

    public Outcome lookup(UUID owner, String key) {
        byte[] hash = keyHash(key);
        return transaction.execute(status -> {
            Stored stored = find(owner, hash);
            if (stored != null)
                return result(stored);
            if (!tryLock(owner, hash))
                return pending();
            stored = find(owner, hash);
            return stored == null ? new Outcome("NOT_FOUND", null, null, 404) : result(stored);
        });
    }

    private Outcome saveFailure(UUID owner, byte[] key, byte[] fingerprint, int status, String code, String message,
            String traceId) {
        jdbc.update(
                "INSERT INTO reservation_requests (owner_id,key_hash,fingerprint,error_status,error_code,error_message,error_trace_id,completed_at) VALUES (?,?,?,?,?,?,?,?)",
                owner, key, fingerprint, status, code, message, traceId, Timestamp.from(clock.instant()));
        return new Outcome("FAILED", null, new Error(code, message, traceId), status);
    }

    private boolean tryLock(UUID owner, byte[] key) {
        byte[] ownerBytes = ByteBuffer.allocate(16).putLong(owner.getMostSignificantBits())
                .putLong(owner.getLeastSignificantBits()).array();
        byte[] combined = ByteBuffer.allocate(ownerBytes.length + key.length).put(ownerBytes).put(key).array();
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class,
                ByteBuffer.wrap(hash(combined)).getLong()));
    }

    private Stored find(UUID owner, byte[] key) {
        var rows = jdbc.query(
                "SELECT fingerprint,reservation_id,error_status,error_code,error_message,error_trace_id FROM reservation_requests WHERE owner_id=? AND key_hash=?",
                (rs, row) -> new Stored(rs.getBytes(1), rs.getObject(2, UUID.class), (Integer) rs.getObject(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)),
                owner, key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Outcome result(Stored stored) {
        if (stored.reservationId() == null)
            return new Outcome("FAILED", null,
                    new Error(stored.errorCode(), stored.errorMessage(), stored.traceId()), stored.errorStatus());
        UUID id = stored.reservationId();
        var result = jdbc.queryForObject("SELECT show_id,expires_at,total_amount,currency FROM reservations WHERE id=?",
                (rs, row) -> new Reservation(id, rs.getObject(1, UUID.class), "HELD", rs.getTimestamp(2).toInstant(),
                        List.of(), new Money(rs.getLong(3), rs.getString(4))),
                id);
        var seats = jdbc.query(
                "SELECT show_seat_id,price_amount,currency FROM reservation_seats WHERE reservation_id=? ORDER BY show_seat_id",
                (rs, row) -> new ReservedSeat(rs.getObject(1, UUID.class), new Money(rs.getLong(2), rs.getString(3))),
                id);
        return new Outcome("COMPLETED",
                new Reservation(id, result.showId(), "HELD", result.expiresAt(), seats, result.total()), null, 201);
    }

    private Reservation fromHold(ReservationService.Hold hold) {
        return new Reservation(hold.id(), hold.showId(), "HELD", hold.expiresAt(),
                hold.seats().stream()
                        .map(s -> new ReservedSeat(s.showSeatId(), new Money(s.priceAmount(), s.currency()))).toList(),
                new Money(hold.totalAmount(), hold.currency()));
    }

    private static Outcome pending() {
        return new Outcome("PENDING", null, null, 202);
    }

    private static byte[] keyHash(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._~-]{1,128}"))
            throw new IllegalArgumentException("Invalid idempotency key");
        return hash(key.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] hash(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
