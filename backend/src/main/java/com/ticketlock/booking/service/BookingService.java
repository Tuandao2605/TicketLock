package com.ticketlock.booking.service;

import com.ticketlock.booking.dto.BookingError;
import com.ticketlock.booking.dto.BookingOutcome;
import com.ticketlock.booking.dto.BookingResponse;
import com.ticketlock.booking.dto.Money;
import com.ticketlock.booking.repository.BookingRepository;
import com.ticketlock.booking.repository.BookingRepository.Row;
import com.ticketlock.booking.repository.BookingRequestRepository;
import com.ticketlock.booking.repository.BookingRequestRepository.Stored;

import com.ticketlock.event.dto.PageResponse;
import com.ticketlock.reservation.repository.ReservationWriteRepository;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@PreAuthorize("hasRole('CUSTOMER')")
public class BookingService {
    private final BookingRepository bookings;
    private final BookingRequestRepository requests;
    private final ReservationWriteRepository reservations;
    private final Clock clock;
    private final TransactionTemplate tx;
    public BookingService(BookingRepository bookings, BookingRequestRepository requests, ReservationWriteRepository reservations, Clock clock, PlatformTransactionManager manager) {
        this.bookings = bookings; this.requests = requests; this.reservations = reservations; this.clock = clock;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public BookingOutcome create(UUID owner, String key, UUID reservationId, String trace) {
        requireOwner(owner);
        if (reservationId == null) throw new IllegalArgumentException();
        byte[] hash = keyHash(key), fingerprint = digest(reservationId.toString().getBytes(StandardCharsets.US_ASCII));
        return tx.execute(t -> {
            if (!lock(owner, hash)) return pending();
            Stored old = stored(owner, hash);
            if (old != null) {
                if (!MessageDigest.isEqual(old.fingerprint(), fingerprint)) return failure(409, "IDEMPOTENCY_KEY_REUSED", "Key đã được dùng cho yêu cầu khác.", trace);
                return replay(old);
            }
            var show = reservations.findShowId(reservationId);
            if (show.isEmpty()) return saveFailure(owner, hash, fingerprint, 404, "NOT_FOUND", "Không tìm thấy reservation.", trace);
            reservations.lockShow(show.get());
            var locked = reservations.lockReservation(reservationId);
            if (locked.isEmpty()) return saveFailure(owner, hash, fingerprint, 404, "NOT_FOUND", "Không tìm thấy reservation.", trace);
            var reservation = locked.get();
            if (!owner.equals(reservation.ownerId())) return saveFailure(owner, hash, fingerprint, 403, "FORBIDDEN", "Không có quyền với reservation.", trace);
            if (bookings.existsForReservation(reservationId)) return saveFailure(owner, hash, fingerprint, 409, "BOOKING_EXISTS", "Reservation đã có booking.", trace);
            if (!reservation.status().equals("HELD") || !clock.instant().isBefore(reservation.expiresAt()))
                return saveFailure(owner, hash, fingerprint, 409, "RESERVATION_UNAVAILABLE", "Reservation không còn hiệu lực.", trace);
            UUID id = UUID.randomUUID(); Instant now = clock.instant();
            bookings.insert(id, reservationId, owner, now);
            requests.saveSuccess(owner, hash, fingerprint, id, now);
            return new BookingOutcome("COMPLETED", booking(row(id), true), null, 201);
        });
    }
    public BookingOutcome lookup(UUID owner, String key) {
        requireOwner(owner);
        byte[] hash = keyHash(key);
        return tx.execute(t -> {
            Stored result = stored(owner, hash);
            if (result != null) return replay(result);
            if (!lock(owner, hash)) return pending();
            result = stored(owner, hash);
            return result == null ? new BookingOutcome("NOT_FOUND", null, null, 404) : replay(result);
        });
    }
    public BookingResponse get(UUID owner, UUID id) {
        requireOwner(owner);
        Row r = row(id);
        if (!r.owner().equals(owner)) throw new AccessDeniedException("Booking ownership required");
        return booking(r, false);
    }
    public PageResponse<BookingResponse> list(UUID owner, int page, int size) {
        requireOwner(owner);
        if (page < 0 || size < 1 || size > 100) throw new IllegalArgumentException();
        long offset = (long) page * size;
        List<BookingResponse> items = bookings.findByOwner(owner, size, offset).stream().map(row -> booking(row, false)).toList();
        return new PageResponse<>(items, page, size, bookings.countByOwner(owner));
    }
    private Row row(UUID id) { return bookings.findById(id).orElseThrow(() -> new NoSuchElementException("Booking not found")); }
    private BookingResponse booking(Row r, boolean initial) {
        String state = initial ? "PENDING" : switch (r.state()) {
            case "RELEASED" -> "CANCELLED";
            case "EXPIRED" -> "EXPIRED";
            case "HELD" -> clock.instant().isBefore(r.expiry()) ? "PENDING" : "EXPIRED";
            default -> throw new IllegalStateException("Unsupported reservation status for booking: " + r.state());
        };
        return new BookingResponse(r.id(), r.reservation(), state, r.expiry(), new Money(r.amount(),r.currency()));
    }
    private Stored stored(UUID owner, byte[] hash) { return requests.find(owner, hash).orElse(null); }
    private BookingOutcome replay(Stored s) { return s.bookingId() == null ? failure(s.errorStatus(),s.code(),s.message(),s.trace()) : new BookingOutcome("COMPLETED", booking(row(s.bookingId()),true),null,201); }
    private BookingOutcome saveFailure(UUID owner, byte[] key, byte[] fingerprint, int status, String code, String message, String trace) {
        requests.saveFailure(owner, key, fingerprint, status, code, message, trace, clock.instant());
        return failure(status,code,message,trace);
    }
    private BookingOutcome failure(int status, String code, String message, String trace) { return new BookingOutcome("FAILED",null,new BookingError(code,message,trace),status); }
    private BookingOutcome pending() { return new BookingOutcome("PENDING",null,null,202); }
    private boolean lock(UUID owner, byte[] hash) {
        byte[] namespace = "booking:".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer input = ByteBuffer.allocate(namespace.length + 16 + hash.length).put(namespace).putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits()).put(hash);
        return requests.tryLock(ByteBuffer.wrap(digest(input.array())).getLong());
    }
    private void requireOwner(UUID owner) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (owner == null || auth == null || !owner.toString().equals(auth.getName())) throw new AccessDeniedException("Invalid principal");
    }
    private byte[] keyHash(String key) { if (key == null || !key.matches("[A-Za-z0-9._~-]{1,128}")) throw new IllegalArgumentException(); return digest(key.getBytes(StandardCharsets.US_ASCII)); }
    private byte[] digest(byte[] data) { try { return MessageDigest.getInstance("SHA-256").digest(data); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); } }
}
