package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.UserNotFoundException;
import io.duno.server.identity.UsernameAlreadyExistsException;
import io.duno.server.developer.DataModelVersionConflictException;
import io.duno.server.developer.ModelRecordNotFoundException;
import io.duno.server.developer.ModelRecordVersionConflictException;
import io.duno.server.developer.ModelRecordRelationTargetNotFoundException;
import io.duno.server.developer.ModelRecordUniqueConflictException;
import io.duno.server.security.MfaAuthenticationException;
import io.duno.server.security.MfaChallengeRequiredException;
import io.duno.server.security.MfaEnrollmentRateLimitException;
import io.duno.server.security.MfaLoginRateLimitException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(
            MethodArgumentNotValidException exception, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiResponse.failure(
                "VALIDATION_ERROR", "请求参数校验失败", traceId(request)));
    }

    @ExceptionHandler(MfaChallengeRequiredException.class)
    public ResponseEntity<ApiResponse<Void>> handleMfaChallengeRequired(
            MfaChallengeRequiredException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.failure(
                "MFA_CHALLENGE_REQUIRED", "请先完成二次验证", traceId(request)));
    }

    @ExceptionHandler(MfaAuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleMfaAuthentication(
            MfaAuthenticationException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.failure(
                "MFA_PRIMARY_AUTHENTICATION_FAILED", "账户名或密码错误，或账户暂时不可用", traceId(request)));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(
            IllegalArgumentException exception, HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiResponse.failure(
                "INVALID_ARGUMENT", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(ModelRecordNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleModelRecordNotFound(
            ModelRecordNotFoundException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.failure(
                "MODEL_RECORD_NOT_FOUND", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(ModelRecordRelationTargetNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleModelRecordRelationTargetNotFound(
            ModelRecordRelationTargetNotFoundException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.failure(
                "MODEL_RECORD_RELATION_TARGET_NOT_FOUND", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(ModelRecordUniqueConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleModelRecordUniqueConflict(
            ModelRecordUniqueConflictException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure(
                "MODEL_RECORD_UNIQUE_CONFLICT", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(ModelRecordVersionConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleModelRecordVersionConflict(
            ModelRecordVersionConflictException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure(
                "MODEL_RECORD_VERSION_CONFLICT", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(DataModelVersionConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleDataModelVersionConflict(
            DataModelVersionConflictException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure(
                "DATA_MODEL_VERSION_CONFLICT", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(UsernameAlreadyExistsException.class)
    public ResponseEntity<ApiResponse<Void>> handleUsernameConflict(
            UsernameAlreadyExistsException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure(
                "USERNAME_ALREADY_EXISTS", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(UserNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(
            UserNotFoundException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.failure(
                "USER_NOT_FOUND", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(IdentityAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(
            IdentityAccessDeniedException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.failure(
                "ACCESS_DENIED", exception.getMessage(), traceId(request)));
    }

    @ExceptionHandler(MfaEnrollmentRateLimitException.class)
    public ResponseEntity<ApiResponse<Void>> handleMfaEnrollmentRateLimit(
            MfaEnrollmentRateLimitException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(ApiResponse.failure(
                "MFA_ENROLLMENT_RATE_LIMITED", "验证码尝试次数过多，请稍后再试", traceId(request)));
    }

    @ExceptionHandler(MfaLoginRateLimitException.class)
    public ResponseEntity<ApiResponse<Void>> handleMfaLoginRateLimit(
            MfaLoginRateLimitException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(ApiResponse.failure(
                "MFA_LOGIN_RATE_LIMITED", "二次验证尝试次数过多，请稍后再试", traceId(request)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(
            Exception exception, HttpServletRequest request) {
        String traceId = traceId(request);
        log.error("Unhandled request failure; traceId={}", traceId, exception);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.failure(
                "INTERNAL_ERROR", "服务器内部错误", traceId));
    }

    private String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String traceId ? traceId : "unknown";
    }
}
