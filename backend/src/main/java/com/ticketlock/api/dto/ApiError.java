package com.ticketlock.api.dto;

public record ApiError(String code, String message, String traceId) { }
