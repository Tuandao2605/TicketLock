package com.ticketlock.booking.dto;

import java.time.Instant;
import java.util.UUID;

public record BookingResponse(UUID id, UUID reservationId, String status, Instant expiresAt, Money total) { }
