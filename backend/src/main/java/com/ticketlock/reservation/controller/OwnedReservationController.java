package com.ticketlock.reservation.controller;

import com.ticketlock.reservation.service.OwnedReservationService;
import com.ticketlock.reservation.service.ReservationLifecycleService;
import com.ticketlock.reservation.service.ReservationRequestService.Error;
import jakarta.servlet.http.HttpServletRequest;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/v1/reservations")
@PreAuthorize("hasRole('CUSTOMER')")
public class OwnedReservationController {
    private final OwnedReservationService service;
    public OwnedReservationController(OwnedReservationService service) { this.service = service; }
    @GetMapping("/{id}")
    public OwnedReservationService.Detail get(@PathVariable UUID id) { return service.get(id); }
    @DeleteMapping("/{id}")
    public ResponseEntity<?> cancel(@PathVariable UUID id, @RequestHeader(value = "X-Reservation-Version", required = false) String version,
            HttpServletRequest request) {
        if (version == null || !version.matches("[0-9]{1,19}")) throw new IllegalArgumentException("Invalid version");
        var result = service.cancel(id, Long.parseLong(version));
        if (result == ReservationLifecycleService.Result.APPLIED || result == ReservationLifecycleService.Result.ALREADY_RELEASED)
            return ResponseEntity.noContent().build();
        return ResponseEntity.status(409).body(error(request, "STATE_CONFLICT", "Reservation đã thay đổi hoặc không thể hủy."));
    }
    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Error> invalid(Exception ex, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(error(request, "INVALID_REQUEST", "Dữ liệu không hợp lệ."));
    }
    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<Error> notFound(Exception ex, HttpServletRequest request) {
        return ResponseEntity.status(404).body(error(request, "NOT_FOUND", "Không tìm thấy reservation."));
    }
    private Error error(HttpServletRequest request, String code, String message) {
        return new Error(code, message, (String) request.getAttribute("ticketlock.traceId"));
    }
}
