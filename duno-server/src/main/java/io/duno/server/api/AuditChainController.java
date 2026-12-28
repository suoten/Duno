package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.audit.AuditChainVerificationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read-only integrity verification endpoint for audit administrators. */
@RestController
@RequestMapping("/api/v1/audit/chain")
public class AuditChainController {
    private final AuditChainVerificationService verification;

    public AuditChainController(AuditChainVerificationService verification) {
        this.verification = verification;
    }

    @GetMapping("/verify")
    public ApiResponse<AuditChainVerificationService.VerificationResult> verify(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(verification.verify(), traceId);
    }
}
