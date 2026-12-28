package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.security.MfaEnrollmentService;
import io.duno.server.security.MfaLoginCompletionService;
import io.duno.server.security.MfaPasswordChallengeService;
import io.duno.server.security.MfaRecoveryCodeManagementService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** MFA enrollment, activation, recovery-code management and two-stage login endpoints. */
@RestController
@RequestMapping("/api/v1/security/mfa")
public class MfaController {
    private final MfaEnrollmentService enrollment;
    private final MfaPasswordChallengeService passwordChallenge;
    private final MfaLoginCompletionService loginCompletion;
    private final MfaRecoveryCodeManagementService recoveryCodeManagement;

    public MfaController(MfaEnrollmentService enrollment,
                         MfaPasswordChallengeService passwordChallenge,
                         MfaLoginCompletionService loginCompletion,
                         MfaRecoveryCodeManagementService recoveryCodeManagement) {
        this.enrollment = enrollment;
        this.passwordChallenge = passwordChallenge;
        this.loginCompletion = loginCompletion;
        this.recoveryCodeManagement = recoveryCodeManagement;
    }

    @GetMapping("/session")
    public ApiResponse<SessionInfo> session(Authentication authentication, HttpServletRequest request) {
        return ApiResponse.ok(new SessionInfo(authentication.getName()), traceId(request));
    }

    public record SessionInfo(String username) { }

    @GetMapping("/status")
    public ApiResponse<MfaEnrollmentService.MfaStatus> status(
            Authentication authentication, HttpServletRequest request) {
        return ApiResponse.ok(enrollment.status(authentication.getName()), traceId(request));
    }

    @PostMapping("/activate")
    public ApiResponse<Activation> activate(@Valid @RequestBody ConfirmRequest body,
                                            Authentication authentication, HttpServletRequest request) {
        List<String> recoveryCodes = enrollment.activate(authentication.getName(), body.code());
        // Enabling MFA invalidates the existing password-authenticated session. The
        // next login must pass through the newly active second-factor challenge.
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(false);
        if (session != null) {
            try {
                session.invalidate();
            } catch (IllegalStateException alreadyInvalidated) {
                // The account is enabled; an already-invalid session is safe.
            }
        }
        return ApiResponse.ok(new Activation(recoveryCodes), traceId(request));
    }

    public record Activation(List<String> recoveryCodes) { }

    @PostMapping("/recovery-codes/rotate")
    public ApiResponse<Activation> rotateRecoveryCodes(@Valid @RequestBody ConfirmRequest body,
                                                       Authentication authentication, HttpServletRequest request) {
        List<String> recoveryCodes = recoveryCodeManagement.rotate(authentication.getName(), body.code());
        return ApiResponse.ok(new Activation(recoveryCodes), traceId(request));
    }

    @PostMapping("/recovery/reset-authenticator")
    public ApiResponse<MfaEnrollmentService.Enrollment> resetAuthenticator(
            @Valid @RequestBody ConfirmRequest body, Authentication authentication, HttpServletRequest request) {
        MfaEnrollmentService.Enrollment enrollment =
                recoveryCodeManagement.resetAuthenticator(authentication.getName(), body.code());
        return ApiResponse.ok(enrollment, traceId(request));
    }

    @PostMapping("/login/challenge")
    public ApiResponse<Void> beginLogin(@Valid @RequestBody PasswordRequest body,
                                        HttpServletRequest request, HttpServletResponse response) {
        passwordChallenge.begin(body.username(), body.password(), request, response);
        return ApiResponse.ok(null, traceId(request));
    }

    @PostMapping("/login/complete")
    public ResponseEntity<ApiResponse<Void>> completeLogin(@Valid @RequestBody ConfirmRequest body,
                                                            HttpServletRequest request,
                                                            HttpServletResponse response) {
        if (!loginCompletion.complete(request, response, body.code())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.failure(
                    "MFA_VERIFICATION_FAILED", "验证码无效，请重试", traceId(request)));
        }
        return ResponseEntity.ok(ApiResponse.ok(null, traceId(request)));
    }

    @PostMapping("/enrollment")
    public ApiResponse<MfaEnrollmentService.Enrollment> begin(Authentication authentication, HttpServletRequest request) {
        return ApiResponse.ok(enrollment.begin(authentication.getName()), traceId(request));
    }

    @PostMapping("/enrollment/confirm")
    public ApiResponse<Void> confirm(@Valid @RequestBody ConfirmRequest body,
                                     Authentication authentication, HttpServletRequest request) {
        enrollment.confirm(authentication.getName(), body.code());
        return ApiResponse.ok(null, traceId(request));
    }

    public record PasswordRequest(
            @NotBlank @Size(max = 120) String username,
            @NotBlank @Size(max = 256) String password) { }

    public record ConfirmRequest(@NotBlank @Pattern(regexp = "[0-9]{6}|[A-Za-z0-9_-]{32}") String code) { }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
