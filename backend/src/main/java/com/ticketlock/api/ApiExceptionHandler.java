package com.ticketlock.api;

import com.ticketlock.api.dto.ApiError;
import com.ticketlock.reservation.service.ReservationRecoveryState.RecoveryInProgressException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.NoSuchElementException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Stable error responses shared by the versioned business API modules. */
@RestControllerAdvice(basePackages = {
        "com.ticketlock.event.controller",
        "com.ticketlock.reservation.controller",
        "com.ticketlock.booking.controller"
})
public class ApiExceptionHandler {
    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class,
            MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ApiError> invalid(Exception exception, HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Dữ liệu không hợp lệ.");
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<ApiError> notFound(HttpServletRequest request) {
        return error(request, HttpStatus.NOT_FOUND, "NOT_FOUND", "Không tìm thấy tài nguyên.");
    }

    @ExceptionHandler({IllegalStateException.class, DataIntegrityViolationException.class})
    public ResponseEntity<ApiError> conflict(HttpServletRequest request) {
        return error(request, HttpStatus.CONFLICT, "STATE_CONFLICT", "Trạng thái không cho phép thao tác.");
    }

    @ExceptionHandler(RecoveryInProgressException.class)
    public ResponseEntity<ApiError> recovering(HttpServletRequest request) {
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "RECOVERY_IN_PROGRESS",
                "Hệ thống đang khôi phục trạng thái đặt ghế. Vui lòng thử lại.");
    }

    @ExceptionHandler(PessimisticLockingFailureException.class)
    public ResponseEntity<ApiError> lockTimeout(HttpServletRequest request) {
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "LOCK_TIMEOUT",
                "Hệ thống đang bận xử lý yêu cầu đồng thời. Vui lòng thử lại.");
    }

    private ResponseEntity<ApiError> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ApiError(code, message,
                (String) request.getAttribute("ticketlock.traceId")));
    }
}
