package com.ticketlock.booking.controller;

import com.ticketlock.booking.dto.BookingError;
import com.ticketlock.booking.dto.BookingOutcome;
import com.ticketlock.booking.dto.BookingResponse;
import com.ticketlock.booking.service.BookingService;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/v1")
@PreAuthorize("hasRole('CUSTOMER')")
public class BookingController {
    private final BookingService service;
    public BookingController(BookingService service) { this.service = service; }
    @PostMapping("/bookings")
    public ResponseEntity<?> create(@RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestBody Map<String,Object> body, Authentication auth, HttpServletRequest request) {
        if (body == null || !body.keySet().equals(Set.of("reservationId")) || !(body.get("reservationId") instanceof String id)) throw new IllegalArgumentException();
        return response(service.create(owner(auth),key,UUID.fromString(id),trace(request)), request, false);
    }
    @GetMapping("/booking-requests")
    public ResponseEntity<?> lookup(@RequestHeader(value="Idempotency-Key",required=false) String key, Authentication auth, HttpServletRequest request) {
        return response(service.lookup(owner(auth),key),request,true);
    }
    @GetMapping("/bookings/{id}")
    public BookingResponse get(@PathVariable UUID id, Authentication auth) { return service.get(owner(auth),id); }
    @GetMapping("/bookings")
    public Object list(@RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size, Authentication auth) { return service.list(owner(auth),page,size); }
    private ResponseEntity<?> response(BookingOutcome outcome, HttpServletRequest request, boolean lookup) {
        if (outcome.status().equals("PENDING")) return ResponseEntity.status(202).header("Retry-After","1").body(Map.of("status","PENDING","traceId",trace(request)));
        if (outcome.status().equals("NOT_FOUND")) return ResponseEntity.status(404).body(error(request,"NOT_FOUND","Không tìm thấy yêu cầu."));
        if (lookup) return ResponseEntity.ok(outcome.error() == null ? Map.of("status","COMPLETED","booking",outcome.booking()) : Map.of("status","FAILED","error",outcome.error()));
        return ResponseEntity.status(outcome.httpStatus()).body(outcome.error() == null ? outcome.booking() : outcome.error());
    }
    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<BookingError> invalid(Exception ex, HttpServletRequest request) { return ResponseEntity.badRequest().body(error(request,"INVALID_REQUEST","Dữ liệu không hợp lệ.")); }
    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<BookingError> notFound(Exception ex, HttpServletRequest request) { return ResponseEntity.status(404).body(error(request,"NOT_FOUND","Không tìm thấy booking.")); }
    private UUID owner(Authentication auth) { return UUID.fromString(auth.getName()); }
    private String trace(HttpServletRequest request) { return (String)request.getAttribute("ticketlock.traceId"); }
    private BookingError error(HttpServletRequest request,String code,String message) { return new BookingError(code,message,trace(request)); }
}
