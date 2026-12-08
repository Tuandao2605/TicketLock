package com.ticketlock.reservation.service;

import com.ticketlock.reservation.repository.ReservationWriteRepository;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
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
    private final ReservationWriteRepository repository;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final int batchSize;
    private final ReservationRecoveryState recoveryState;

    public ReservationLifecycleService(ReservationWriteRepository repository, Clock clock, PlatformTransactionManager manager,
            @Value("${ticketlock.reservation.expiry-batch-size:100}") int batchSize,
            ReservationRecoveryState recoveryState) {
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("Invalid expiry batch size");
        this.repository = repository;
        this.clock = clock;
        this.batchSize = batchSize;
        this.recoveryState = recoveryState;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public enum Result { APPLIED, STALE, EXPIRED, NOT_DUE, FORBIDDEN, NOT_FOUND, ALREADY_RELEASED }
    private enum Action { RELEASE, EXPIRE, CONFIRM }

    public Result release(UUID reservationId, long version) { return execute(reservationId, version, Action.RELEASE); }
    public Result expire(UUID reservationId, long version) { return execute(reservationId, version, Action.EXPIRE); }
    public Result confirm(UUID reservationId, long version) { return execute(reservationId, version, Action.CONFIRM); }

    private Result execute(UUID id, long version, Action action) {
        recoveryState.requireReady();
        if (id == null || version < 0) throw new IllegalArgumentException("Invalid reservation command");
        return transaction.execute(status -> transition(id, version, action, null));
    }

    Result releaseOwned(UUID id, long version, UUID ownerId) {
        recoveryState.requireReady();
        if (id == null || ownerId == null || version < 0) throw new IllegalArgumentException("Invalid reservation command");
        return transaction.execute(status -> transition(id, version, Action.RELEASE, ownerId));
    }

    private Result transition(UUID id, long version, Action action, UUID ownerId) {
        var show = repository.findShowId(id);
        if (show.isEmpty()) return ownerId == null ? Result.STALE : Result.NOT_FOUND;
        UUID showId = show.get();
        // Every inventory writer locks the show first, including hold and snapshot.
        repository.lockShow(showId);
        var rows = repository.lockReservation(id);
        if (rows.isEmpty()) return ownerId == null ? Result.STALE : Result.NOT_FOUND;
        var reservation = rows.get();
        if (ownerId != null && !ownerId.equals(reservation.ownerId())) return Result.FORBIDDEN;
        if (ownerId != null && reservation.status().equals("RELEASED")) return Result.ALREADY_RELEASED;
        if (!reservation.showId().equals(showId) || !reservation.status().equals("HELD") || reservation.version() != version)
            return Result.STALE;
        boolean expired = !clock.instant().isBefore(reservation.expiresAt());
        if (action == Action.CONFIRM && expired) return Result.EXPIRED;
        if (action == Action.EXPIRE && !expired) return Result.NOT_DUE;

        int expected = repository.countSeats(id);
        if (expected == 0) throw new IllegalStateException("Reservation has no seats");
        String target = action == Action.CONFIRM ? "SOLD" : "AVAILABLE";
        int updated = repository.transitionSeats(id, showId, target, action == Action.CONFIRM ? id : null);
        if (updated != expected) throw new IllegalStateException("Reservation seats changed");
        String reservationStatus = switch (action) {
            case CONFIRM -> "CONFIRMED";
            case RELEASE -> "RELEASED";
            case EXPIRE -> "EXPIRED";
        };
        int transitioned = repository.transitionReservation(id, version, reservationStatus);
        if (transitioned != 1) throw new IllegalStateException("Reservation changed");
        repository.incrementSeatMapVersion(showId);
        return Result.APPLIED;
    }

    /** Repeated batches are safe; each candidate is rechecked under lock. */
    @Scheduled(fixedDelayString = "${ticketlock.reservation.expiry-interval-ms:30000}")
    public void expireDue() {
        for (var candidate : repository.findDue(clock.instant(), batchSize)) {
            try { expire(candidate.id(), candidate.version()); }
            catch (RuntimeException e) { log.error("Unable to expire reservation {}", candidate.id(), e); }
        }
    }

    /** Runs all due batches and propagates failures so readiness cannot open on partial recovery. */
    public int expireDueForRecovery() {
        int expired = 0;
        while (true) {
            var candidates = repository.findDue(clock.instant(), batchSize);
            if (candidates.isEmpty()) return expired;
            for (var candidate : candidates) {
                Result result = transaction.execute(status -> transition(candidate.id(), candidate.version(), Action.EXPIRE, null));
                if (result == Result.APPLIED) expired++;
            }
        }
    }
}
