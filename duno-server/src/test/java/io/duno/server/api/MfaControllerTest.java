package io.duno.server.api;

import io.duno.server.security.MfaEnrollmentService;
import io.duno.server.security.MfaLoginCompletionService;
import io.duno.server.security.MfaPasswordChallengeService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MfaControllerTest {
    private final MfaEnrollmentService enrollment = mock(MfaEnrollmentService.class);
    private final MfaPasswordChallengeService passwordChallenge = mock(MfaPasswordChallengeService.class);
    private final MfaLoginCompletionService loginCompletion = mock(MfaLoginCompletionService.class);
    private final MfaController controller = new MfaController(enrollment, passwordChallenge, loginCompletion);

    @Test
    void passwordChallengeDelegatesCredentialsAndReturnsTraceId() {
        MockHttpServletRequest request = requestWithTraceId();
        MockHttpServletResponse response = new MockHttpServletResponse();

        var result = controller.beginLogin(
                new MfaController.PasswordRequest("alice", "secret"), request, response);

        verify(passwordChallenge).begin("alice", "secret", request, response);
        assertTrue(result.success());
        assertEquals("trace-123", result.traceId());
    }

    @Test
    void rejectedSecondFactorReturnsUnauthorizedEnvelope() {
        MockHttpServletRequest request = requestWithTraceId();
        when(loginCompletion.complete(eq(request), any(), eq("000000"))).thenReturn(false);

        var response = controller.completeLogin(
                new MfaController.ConfirmRequest("000000"), request, new MockHttpServletResponse());

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertFalse(response.getBody().success());
        assertEquals("MFA_VERIFICATION_FAILED", response.getBody().code());
        assertEquals("trace-123", response.getBody().traceId());
    }

    @Test
    void successfulSecondFactorReturnsOkEnvelope() {
        MockHttpServletRequest request = requestWithTraceId();
        when(loginCompletion.complete(eq(request), any(), eq("123456"))).thenReturn(true);

        var response = controller.completeLogin(
                new MfaController.ConfirmRequest("123456"), request, new MockHttpServletResponse());

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().success());
        verify(loginCompletion).complete(eq(request), any(), eq("123456"));
    }

    @Test
    void sessionEndpointReturnsAuthenticatedUsername() {
        MockHttpServletRequest request = requestWithTraceId();
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(
                "alice", null, java.util.List.of());

        var response = controller.session(authentication, request);

        assertEquals("alice", response.data().username());
        assertEquals("trace-123", response.traceId());
    }

    @Test
    void requestDtosRejectBlankAndOversizedCredentialsAndMalformedFactors() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertTrue(validator.validate(new MfaController.PasswordRequest("alice", "secret")).isEmpty());
            assertTrue(validator.validate(new MfaController.ConfirmRequest("123456")).isEmpty());
            assertTrue(validator.validate(new MfaController.ConfirmRequest("A".repeat(32))).isEmpty());
            assertFalse(validator.validate(new MfaController.PasswordRequest(" ", "secret")).isEmpty());
            assertFalse(validator.validate(new MfaController.PasswordRequest("alice", "")).isEmpty());
            assertFalse(validator.validate(new MfaController.PasswordRequest("u".repeat(121), "secret")).isEmpty());
            assertFalse(validator.validate(new MfaController.ConfirmRequest("12345")).isEmpty());
            assertFalse(validator.validate(new MfaController.ConfirmRequest("A".repeat(31))).isEmpty());
        }
    }

    private MockHttpServletRequest requestWithTraceId() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE, "trace-123");
        return request;
    }
}
