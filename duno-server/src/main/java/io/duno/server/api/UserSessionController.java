package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.security.UserSessionRegistryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/security/sessions")
public class UserSessionController {
    private final UserSessionRegistryService sessions;

    public UserSessionController(UserSessionRegistryService sessions) {
        this.sessions = sessions;
    }

    @GetMapping
    public ApiResponse<List<UserSessionRegistryService.SessionView>> list(
            Authentication authentication, HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return ApiResponse.ok(List.of(), traceId(request));
        }
        return ApiResponse.ok(sessions.list(authentication.getName(), session.getId()), traceId(request));
    }

    @PostMapping("/{sessionToken}/revoke")
    public ApiResponse<Boolean> revoke(
            @PathVariable @Pattern(regexp = "[0-9a-f]{64}") String sessionToken,
            Authentication authentication, HttpServletRequest request) {
        boolean revoked = sessions.revoke(authentication.getName(), sessionToken);
        if (revoked && request.getSession(false) != null
                && UserSessionRegistryService.digest(request.getSession(false).getId()).equals(sessionToken)) {
            SecurityContextHolder.clearContext();
            HttpSession current = request.getSession(false);
            if (current != null) {
                try {
                    current.invalidate();
                } catch (IllegalStateException alreadyInvalidated) {
                    // Another concurrent request already invalidated this session.
                }
            }
        }
        return ApiResponse.ok(revoked, traceId(request));
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
