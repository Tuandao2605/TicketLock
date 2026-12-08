package com.ticketlock.reservation.controller;

import com.ticketlock.api.dto.ApiError;
import com.ticketlock.reservation.service.OwnedReservationService;
import com.ticketlock.reservation.service.ReservationLifecycleService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/reservations")
@PreAuthorize("hasRole('CUSTOMER')")
public class OwnedReservationController {
    private final OwnedReservationService service;
    public OwnedReservationController(OwnedReservationService service) { this.service = service; }
    @GetMapping("/{id}")
    public OwnedReservationService.Detail get(@PathVariable UUID id, Authentication authentication) {
        return service.get(owner(authentication), id);
    }
    @DeleteMapping("/{id}")
    public ResponseEntity<?> cancel(@PathVariable UUID id, @RequestHeader(value = "X-Reservation-Version", required = false) String version,
            HttpServletRequest request, Authentication authentication) {
        if (version == null || !version.matches("[0-9]{1,19}")) throw new IllegalArgumentException("Invalid version");
        var result = service.cancel(owner(authentication), id, Long.parseLong(version));
        if (result == ReservationLifecycleService.Result.APPLIED || result == ReservationLifecycleService.Result.ALREADY_RELEASED)
            return ResponseEntity.noContent().build();
        return ResponseEntity.status(409).body(new ApiError("STATE_CONFLICT",
                "Reservation đã thay đổi hoặc không thể hủy.", trace(request)));
    }
    private UUID owner(Authentication authentication) {
        return UUID.fromString(authentication.getName());
    }
    private String trace(HttpServletRequest request) {
        return (String) request.getAttribute("ticketlock.traceId");
    }
}
