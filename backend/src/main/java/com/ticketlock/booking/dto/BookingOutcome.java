package com.ticketlock.booking.dto;

public record BookingOutcome(String status, BookingResponse booking, BookingError error, int httpStatus) { }
