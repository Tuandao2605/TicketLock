package com.ticketlock.reservation.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Internal commands: caller is responsible for authorization. */
@Service
public class ReservationLifecycleService {
    private static final Logger log = LoggerFactory.getLogger(ReservationLifecycleService.class);
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final int batchSize;

    public ReservationLifecycleService(JdbcTemplate jdbc, Clock clock, PlatformTransactionManager manager,
            @Value("${ticketlock.reservation.expiry-batch-size:100}") int batchSize) {
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("Invalid expiry batch size");
        this.jdbc = jdbc;
        this.clock = clock;
        this.batchSize = batchSize;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public enum Result { APPLIED, STALE, EXPIRED, NOT_DUE }
    private enum Action { RELEASE, EXPIRE, CONFIRM }
    private record Reservation(UUID showId, String status, long version, Instant expiresAt) { }
    private record Candidate(UUID id, long version) { }

    public Result release(UUID reservationId, long version) { return execute(reservationId, version, Action.RELEASE); }
    public Result expire(UUID reservationId, long version) { return execute(reservationId, version, Action.EXPIRE); }
    public Result confirm(UUID reservationId, long version) { return execute(reservationId, version, Action.CONFIRM); }

    private Result execute(UUID id, long version, Action action) {
        if (id == null || version < 0) throw new IllegalArgumentException("Invalid reservation command");
        return transaction.execute(status -> transition(id, version, action));
    }

    private Result transition(UUID id, long version, Action action) {
        List<UUID> shows = jdbc.query("SELECT show_id FROM reservations WHERE id=?", (rs, row) -> rs.getObject(1, UUID.class), id);
        if (shows.isEmpty()) return Result.STALE;
        UUID showId = shows.get(0);
        // Every inventory writer locks the show first, including hold and snapshot.
        jdbc.queryForObject("SELECT id FROM shows WHERE id=? FOR UPDATE", UUID.class, showId);
        List<Reservation> rows = jdbc.query("SELECT show_id, status, version, expires_at FROM reservations WHERE id=? FOR UPDATE",
                (rs, row) -> new Reservation(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getTimestamp(4).toInstant()), id);
        if (rows.isEmpty()) return Result.STALE;
        Reservation reservation = rows.get(0);
        if (!reservation.showId().equals(showId) || !reservation.status().equals("HELD") || reservation.version() != version)
            return Result.STALE;
        boolean expired = !clock.instant().isBefore(reservation.expiresAt());
        if (action == Action.CONFIRM && expired) return Result.EXPIRED;
        if (action == Action.EXPIRE && !expired) return Result.NOT_DUE;

        int expected = jdbc.queryForObject("SELECT count(*) FROM reservation_seats WHERE reservation_id=?", Integer.class, id);
        if (expected == 0) throw new IllegalStateException("Reservation has no seats");
        String target = action == Action.CONFIRM ? "SOLD" : "AVAILABLE";
        int updated = jdbc.update("""
                UPDATE show_seats SET status=?, reservation_id=?, hold_expires_at=NULL, version=version+1
                WHERE show_id=? AND status='HELD' AND reservation_id=?
                  AND id IN (SELECT show_seat_id FROM reservation_seats WHERE reservation_id=?)
                """, target, action == Action.CONFIRM ? id : null, showId, id, id);
        if (updated != expected) throw new IllegalStateException("Reservation seats changed");
        String reservationStatus = switch (action) {
            case CONFIRM -> "CONFIRMED";
            case RELEASE -> "RELEASED";
            case EXPIRE -> "EXPIRED";
        };
        int transitioned = jdbc.update("UPDATE reservations SET status=?, version=version+1 WHERE id=? AND status='HELD' AND version=?",
                reservationStatus, id, version);
        if (transitioned != 1) throw new IllegalStateException("Reservation changed");
        jdbc.update("UPDATE shows SET seat_map_version=seat_map_version+1 WHERE id=?", showId);
        return Result.APPLIED;
    }

    /** Repeated batches are safe; each candidate is rechecked under lock. */
    @Scheduled(fixedDelayString = "${ticketlock.reservation.expiry-interval-ms:30000}")
    public void expireDue() {
        List<Candidate> candidates = jdbc.query("""
                SELECT id, version FROM reservations WHERE status='HELD' AND expires_at <= ?
                ORDER BY expires_at, id LIMIT ?
                """, (rs, row) -> new Candidate(rs.getObject(1, UUID.class), rs.getLong(2)),
                Timestamp.from(clock.instant()), batchSize);
        for (Candidate candidate : candidates) {
            try { expire(candidate.id(), candidate.version()); }
            catch (RuntimeException e) { log.error("Unable to expire reservation {}", candidate.id(), e); }
        }
    }
}
