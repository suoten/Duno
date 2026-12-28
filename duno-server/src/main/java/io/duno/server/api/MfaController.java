package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.security.MfaEnrollmentService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated self-service MFA enrollment endpoints. */
@RestController
@RequestMapping("/api/v1/security/mfa")
public class MfaController {
    private final MfaEnrollmentService enrollment;

    public MfaController(MfaEnrollmentService enrollment) {
        this.enrollment = enrollment;
    }

    @PostMapping("/enrollment")
    public ApiResponse<MfaEnrollmentService.Enrollment> begin(
            Authentication authentication, HttpServletRequest request) {
        return ApiResponse.ok(enrollment.begin(authentication.getName()), traceId(request));
    }

    @PostMapping("/enrollment/confirm")
    public ApiResponse<Void> confirm(@Valid @RequestBody ConfirmRequest body,
                                     Authentication authentication, HttpServletRequest request) {
        enrollment.confirm(authentication.getName(), body.code());
        return ApiResponse.ok(null, traceId(request));
    }

    public record ConfirmRequest(@NotBlank @Pattern(regexp = "[0-9]{6}") String code) { }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
