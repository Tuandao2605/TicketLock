package com.ticketlock.booking.controller;

import com.ticketlock.api.dto.ApiError;
import com.ticketlock.booking.dto.BookingOutcome;
import com.ticketlock.booking.service.BookingService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasRole('CUSTOMER')")
public class BookingController {
    private final BookingService service;

    public BookingController(BookingService service) {
        this.service = service;
    }

    @PostMapping("/bookings")
    public ResponseEntity<?> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody Map<String, Object> body, Authentication authentication, HttpServletRequest request) {
        if (body == null || !body.keySet().equals(Set.of("reservationId"))
                || !(body.get("reservationId") instanceof String id)) {
            throw new IllegalArgumentException("Invalid booking request");
        }
        var outcome = service.create(owner(authentication), key, UUID.fromString(id), trace(request));
        return response(outcome, request, false);
    }

    @GetMapping("/booking-requests")
    public ResponseEntity<?> lookup(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        return response(service.lookup(owner(authentication), key), request, true);
    }

    @GetMapping("/bookings/{id}")
    public Object get(@PathVariable UUID id, Authentication authentication) {
        return service.get(owner(authentication), id);
    }

    @GetMapping("/bookings")
    public Object list(@RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size, Authentication authentication) {
        return service.list(owner(authentication), page, size);
    }

    private ResponseEntity<?> response(BookingOutcome outcome, HttpServletRequest request, boolean lookup) {
        if ("PENDING".equals(outcome.status())) {
            return ResponseEntity.accepted().header("Retry-After", "1")
                    .body(Map.of("status", "PENDING", "traceId", trace(request)));
        }
        if ("NOT_FOUND".equals(outcome.status())) {
            return ResponseEntity.status(404).body(error(request, "NOT_FOUND", "Không tìm thấy yêu cầu."));
        }
        if (lookup) {
            Object body = outcome.error() == null
                    ? Map.of("status", "COMPLETED", "booking", outcome.booking())
                    : Map.of("status", "FAILED", "error", outcome.error());
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.status(outcome.httpStatus())
                .body(outcome.error() == null ? outcome.booking() : outcome.error());
    }

    private UUID owner(Authentication authentication) {
        return UUID.fromString(authentication.getName());
    }

    private String trace(HttpServletRequest request) {
        return (String) request.getAttribute("ticketlock.traceId");
    }

    private ApiError error(HttpServletRequest request, String code, String message) {
        return new ApiError(code, message, trace(request));
    }
}
