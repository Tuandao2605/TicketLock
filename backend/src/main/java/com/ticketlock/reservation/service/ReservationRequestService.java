package com.ticketlock.reservation.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import com.ticketlock.reservation.repository.ReservationRequestRepository;
import com.ticketlock.reservation.repository.ReservationRequestRepository.Stored;
import com.ticketlock.reservation.repository.ReservationReadRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReservationRequestService {
    private final ReservationRequestRepository repository;
    private final ReservationReadRepository reads;
    private final ReservationService reservations;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final ReservationRecoveryState recoveryState;

    public ReservationRequestService(ReservationRequestRepository repository, ReservationReadRepository reads, ReservationService reservations, Clock clock,
            PlatformTransactionManager manager, ReservationRecoveryState recoveryState) {
        this.repository = repository;
        this.reads = reads;
        this.reservations = reservations;
        this.clock = clock;
        this.recoveryState = recoveryState;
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

    public Outcome create(UUID owner, String key, UUID show, List<UUID> ids, String traceId) {
        recoveryState.requireReady();
        byte[] keyHash = keyHash(key);
        List<UUID> ordered = reservations.validateSelection(show, owner, ids);
        byte[] fingerprint = hash(
                (show + ":" + ordered.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",")))
                        .getBytes(StandardCharsets.UTF_8));
        Outcome outcome = transaction.execute(status -> {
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
                repository.saveSuccess(owner, keyHash, fingerprint, hold.id(), clock.instant());
                return new Outcome("COMPLETED", fromHold(hold), null, 201);
            } catch (ReservationService.InvalidSeat ex) {
                return saveFailure(owner, keyHash, fingerprint, 400, "INVALID_REQUEST", "Ghế không thuộc show.",
                        traceId);
            } catch (ReservationService.Unavailable ex) {
                return saveFailure(owner, keyHash, fingerprint, 409, "SEAT_UNAVAILABLE",
                        "Show hoặc ghế không còn khả dụng.", traceId);
            }
        });
        return outcome;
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
        repository.saveFailure(owner, key, fingerprint, status, code, message, traceId, clock.instant());
        return new Outcome("FAILED", null, new Error(code, message, traceId), status);
    }

    private boolean tryLock(UUID owner, byte[] key) {
        byte[] ownerBytes = ByteBuffer.allocate(16).putLong(owner.getMostSignificantBits())
                .putLong(owner.getLeastSignificantBits()).array();
        byte[] combined = ByteBuffer.allocate(ownerBytes.length + key.length).put(ownerBytes).put(key).array();
        return repository.tryLock(ByteBuffer.wrap(hash(combined)).getLong());
    }

    private Stored find(UUID owner, byte[] key) {
        return repository.find(owner, key).orElse(null);
    }

    private Outcome result(Stored stored) {
        if (stored.reservationId() == null)
            return new Outcome("FAILED", null,
                    new Error(stored.errorCode(), stored.errorMessage(), stored.traceId()), stored.errorStatus());
        UUID id = stored.reservationId();
        var result = reads.findHeader(id).orElseThrow(() -> new IllegalStateException("Reservation not found"));
        var seats = reads.findSeats(id).stream()
                .map(seat -> new ReservedSeat(seat.showSeatId(), new Money(seat.priceAmount(), seat.currency())))
                .toList();
        return new Outcome("COMPLETED",
                new Reservation(id, result.showId(), "HELD", result.expiresAt(), seats,
                        new Money(result.totalAmount(), result.currency())), null, 201);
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
