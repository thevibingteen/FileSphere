package com.filesphere.exception;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.LocalDateTime;
import java.util.stream.Collectors;

/**
 * @RestControllerAdvice means: "these @ExceptionHandler methods apply to
 * EVERY controller in the app." Instead of writing try/catch in every
 * controller method, we throw exceptions from our services and let this
 * one class translate them into safe, consistent JSON responses.
 *
 * SECURITY NOTE: the generic Exception handler at the bottom deliberately
 * hides the real error message from the client and only logs it on the
 * server. This prevents leaking internal details (stack traces, SQL,
 * file paths) to an attacker.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(EmailAlreadyExistsException.class)
    public ResponseEntity<ApiError> handleEmailExists(EmailAlreadyExistsException ex, HttpServletRequest req) {
        return build(HttpStatus.CONFLICT, ex.getMessage(), req);
    }

    @ExceptionHandler(BadCredentialsException.class)
    public ResponseEntity<ApiError> handleBadCredentials(BadCredentialsException ex, HttpServletRequest req) {
        return build(HttpStatus.UNAUTHORIZED, "Invalid email or password", req);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ApiError> handleNotFound(ResourceNotFoundException ex, HttpServletRequest req) {
        return build(HttpStatus.NOT_FOUND, ex.getMessage(), req);
    }

    @ExceptionHandler(UnauthorizedActionException.class)
    public ResponseEntity<ApiError> handleUnauthorized(UnauthorizedActionException ex, HttpServletRequest req) {
        return build(HttpStatus.FORBIDDEN, ex.getMessage(), req);
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<ApiError> handleInvalidRequest(InvalidRequestException ex, HttpServletRequest req) {
        return build(HttpStatus.BAD_REQUEST, ex.getMessage(), req);
    }

    @ExceptionHandler(DuplicateFileException.class)
    public ResponseEntity<ApiError> handleDuplicateFile(DuplicateFileException ex, HttpServletRequest req) {
        return build(HttpStatus.CONFLICT, ex.getMessage(), req);
    }

    @ExceptionHandler(FolderNotEmptyException.class)
    public ResponseEntity<ApiError> handleFolderNotEmpty(FolderNotEmptyException ex, HttpServletRequest req) {
        return build(HttpStatus.BAD_REQUEST, ex.getMessage(), req);
    }

    @ExceptionHandler(ShareLinkExpiredException.class)
    public ResponseEntity<ApiError> handleShareExpired(ShareLinkExpiredException ex, HttpServletRequest req) {
        return build(HttpStatus.GONE, ex.getMessage(), req);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiError> handleMaxUploadSize(MaxUploadSizeExceededException ex, HttpServletRequest req) {
        return build(HttpStatus.PAYLOAD_TOO_LARGE, "File exceeds the maximum allowed upload size.", req);
    }

    @ExceptionHandler(StorageQuotaExceededException.class)
    public ResponseEntity<ApiError> handleQuotaExceeded(StorageQuotaExceededException ex, HttpServletRequest req) {
        return build(HttpStatus.PAYLOAD_TOO_LARGE, ex.getMessage(), req);
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiError> handleOptimisticLock(OptimisticLockingFailureException ex, HttpServletRequest req) {
        return build(HttpStatus.CONFLICT, "Resource was modified concurrently. Please retry.", req);
    }

    @ExceptionHandler(StorageException.class)
    public ResponseEntity<ApiError> handleStorage(StorageException ex, HttpServletRequest req) {
        log.error("Storage error at {}", req.getRequestURI(), ex);
        return build(HttpStatus.BAD_GATEWAY, ex.getMessage(), req);
    }

    // Triggered automatically when @Valid on a DTO fails (e.g. password too short)
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest req) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .collect(Collectors.joining(", "));
        return build(HttpStatus.BAD_REQUEST, message, req);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiError> handleConstraintViolation(ConstraintViolationException ex, HttpServletRequest req) {
        String message = ex.getConstraintViolations().stream()
                .map(v -> v.getMessage())
                .collect(Collectors.joining(", "));
        return build(HttpStatus.BAD_REQUEST, message, req);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ApiError> handleBadParameterOrBody(Exception ex, HttpServletRequest req) {
        return build(HttpStatus.BAD_REQUEST, "Invalid request parameter or body.", req);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex, HttpServletRequest req) {
        return build(HttpStatus.METHOD_NOT_ALLOWED, ex.getMessage(), req);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiError> handleNoResourceFound(NoResourceFoundException ex, HttpServletRequest req) {
        return build(HttpStatus.NOT_FOUND, "Requested endpoint or resource was not found.", req);
    }

    @ExceptionHandler(ProtectiveModeActiveException.class)
    public ResponseEntity<ApiError> handleProtectiveModeActive(ProtectiveModeActiveException ex, HttpServletRequest req) {
        ApiError error = new ApiError(
                LocalDateTime.now(),
                HttpStatus.LOCKED.value(),
                ex.getMessage(),
                req.getRequestURI(),
                "PROTECTIVE_MODE_ACTIVE",
                ex.getRestrictedOperation() != null ? ex.getRestrictedOperation().name() : null,
                ex.getTriggeringAlertId(),
                ex.getRiskScoreAtActivation()
        );
        return ResponseEntity.status(HttpStatus.LOCKED).body(error);
    }

    @ExceptionHandler(IntegrityViolationException.class)
    public ResponseEntity<ApiError> handleIntegrityViolation(IntegrityViolationException ex,
                                                             HttpServletRequest req,
                                                             HttpServletResponse res) {
        if (res != null && !res.isCommitted()) {
            try {
                res.reset();
            } catch (IllegalStateException ignored) {
                // Ignore if underlying container already committed the stream
            }
        }
        ApiError error = new ApiError(
                LocalDateTime.now(),
                ex.getHttpStatus().value(),
                ex.getMessage(),
                req.getRequestURI(),
                ex.getErrorCode(),
                null,
                null,
                null
        ).withIntegrityContext(
                ex.getFailureReason() != null ? ex.getFailureReason().name() : null,
                ex.getFileId(),
                ex.getCheckpointId(),
                ex.getExpectedChecksum(),
                ex.getActualChecksum()
        );
        return ResponseEntity.status(ex.getHttpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(error);
    }

    // Catch-all safety net for anything we didn't anticipate
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleGeneric(Exception ex, HttpServletRequest req) {
        log.error("Unhandled exception at {}", req.getRequestURI(), ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong. Please try again.", req);
    }

    private ResponseEntity<ApiError> build(HttpStatus status, String message, HttpServletRequest req) {
        ApiError error = new ApiError(LocalDateTime.now(), status.value(), message, req.getRequestURI());
        return ResponseEntity.status(status).body(error);
    }
}
