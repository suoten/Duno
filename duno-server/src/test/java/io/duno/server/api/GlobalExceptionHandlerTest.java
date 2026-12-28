package io.duno.server.api;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import io.duno.server.security.MfaEnrollmentRateLimitException;
import io.duno.server.security.MfaLoginRateLimitException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.MethodArgumentNotValidException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void missingMfaChallengeReturnsUnauthorizedInsteadOfInternalError() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-mfa-required");

        var response = handler.handleMfaChallengeRequired(
                new io.duno.server.security.MfaChallengeRequiredException(), request);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("MFA_CHALLENGE_REQUIRED", response.getBody().code());
        assertEquals("请先完成二次验证", response.getBody().message());
        assertEquals("trace-mfa-required", response.getBody().traceId());
    }

    @Test
    void staleDataModelDraftVersionReturnsConflict() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-model-conflict");

        var response = handler.handleDataModelVersionConflict(
                new io.duno.server.developer.DataModelVersionConflictException(), request);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("DATA_MODEL_VERSION_CONFLICT", response.getBody().code());
        assertEquals("模型草稿已被其他操作更新，请刷新后重新编辑", response.getBody().message());
        assertEquals("trace-model-conflict", response.getBody().traceId());
    }

    @Test
    void unexpectedFailureReturnsGenericMessageAndTraceId() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-123");
        IllegalStateException internal = new IllegalStateException("database password leaked");

        var response = handler.handleUnexpected(internal, request);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("INTERNAL_ERROR", response.getBody().code());
        assertEquals("服务器内部错误", response.getBody().message());
        assertEquals("trace-123", response.getBody().traceId());
        assertFalse(response.getBody().message().contains("database password"));
    }

    @Test
    void invalidArgumentsReturnBadRequestWithTraceId() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-invalid");

        var response = handler.handleBadRequest(new IllegalArgumentException("页码不能小于0"), request);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("INVALID_ARGUMENT", response.getBody().code());
        assertEquals("页码不能小于0", response.getBody().message());
        assertEquals("trace-invalid", response.getBody().traceId());
    }


    @Test
    void mfaEnrollmentLockoutReturnsTooManyRequests() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-mfa");
        var response = handler.handleMfaEnrollmentRateLimit(new MfaEnrollmentRateLimitException(), request);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("MFA_ENROLLMENT_RATE_LIMITED", response.getBody().code());
        assertEquals("trace-mfa", response.getBody().traceId());
    }

    @Test
    void mfaLoginLockoutReturnsTooManyRequestsWithoutLeakingDetails() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-mfa-login");

        var response = handler.handleMfaLoginRateLimit(new MfaLoginRateLimitException(), request);

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("MFA_LOGIN_RATE_LIMITED", response.getBody().code());
        assertEquals("二次验证尝试次数过多，请稍后再试", response.getBody().message());
        assertEquals("trace-mfa-login", response.getBody().traceId());
    }

    @Test
    void missingTraceAttributeUsesUnknownFallback() {
        HttpServletRequest request = new MockHttpServletRequest();

        var response = handler.handleUnexpected(new RuntimeException("internal"), request);

        assertNotNull(response.getBody());
        assertEquals("unknown", response.getBody().traceId());
    }
}
