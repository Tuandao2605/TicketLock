package com.ticketlock.booking.dto;

public record BookingError(String code, String message, String traceId) { }
