package com.ticketlock.reservation.controller;

import com.ticketlock.reservation.service.ReservationRequestService;
import com.ticketlock.reservation.service.ReservationRequestService.Outcome;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasRole('CUSTOMER')")
public class ReservationRequestController {
    private final ReservationRequestService service;

    public ReservationRequestController(ReservationRequestService service) {
        this.service = service;
    }

    @PostMapping("/reservations")
    public ResponseEntity<?> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody Map<String, Object> body, Authentication authentication, HttpServletRequest request) {
        if (body == null || !body.keySet().equals(Set.of("showId", "showSeatIds"))
                || !(body.get("showId") instanceof String show)
                || !(body.get("showSeatIds") instanceof List<?> seats)
                || seats.stream().anyMatch(x -> !(x instanceof String)))
            throw new IllegalArgumentException("Invalid body");
        UUID showId = UUID.fromString(show);
        List<UUID> ids = seats.stream().map(x -> UUID.fromString((String) x)).toList();
        Outcome result = service.create(UUID.fromString(authentication.getName()), key, showId, ids, trace(request));
        return response(result, request, false);
    }

    @GetMapping("/reservation-requests")
    public ResponseEntity<?> lookup(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        return response(service.lookup(UUID.fromString(authentication.getName()), key), request, true);
    }

    private ResponseEntity<?> response(Outcome result, HttpServletRequest request, boolean lookup) {
        if (result.status().equals("PENDING"))
            return ResponseEntity.status(202).header("Retry-After", "1")
                    .body(Map.of("status", "PENDING", "traceId", trace(request)));
        if (result.status().equals("NOT_FOUND"))
            return ResponseEntity.status(404)
                    .body(new ReservationRequestService.Error("NOT_FOUND", "Không tìm thấy yêu cầu.", trace(request)));
        if (lookup)
            return ResponseEntity.ok(result.error() == null
                    ? Map.of("status", "COMPLETED", "reservation", result.reservation())
                    : Map.of("status", "FAILED", "error", result.error()));
        return ResponseEntity.status(result.httpStatus())
                .body(result.error() == null ? result.reservation() : result.error());
    }

    private String trace(HttpServletRequest request) {
        return (String) request.getAttribute("ticketlock.traceId");
    }

    @ExceptionHandler({ IllegalArgumentException.class, HttpMessageNotReadableException.class })
    public ResponseEntity<?> invalid(Exception ex, HttpServletRequest request) {
        return ResponseEntity.badRequest()
                .body(new ReservationRequestService.Error("INVALID_REQUEST", "Dữ liệu không hợp lệ.", trace(request)));
    }
}
