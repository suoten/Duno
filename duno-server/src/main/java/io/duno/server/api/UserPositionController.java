package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.UserPositionAssignmentService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/identity/users/{userId}/positions/{positionCode}")
public class UserPositionController {
    private final UserPositionAssignmentService assignments;

    public UserPositionController(UserPositionAssignmentService assignments) {
        this.assignments = assignments;
    }

    @PutMapping
    public ApiResponse<Boolean> assign(
            @PathVariable long userId,
            @PathVariable String positionCode,
            HttpServletRequest request) {
        return ApiResponse.ok(assignments.assign(userId, positionCode), traceId(request));
    }

    @DeleteMapping
    public ApiResponse<Boolean> revoke(
            @PathVariable long userId,
            @PathVariable String positionCode,
            HttpServletRequest request) {
        return ApiResponse.ok(assignments.revoke(userId, positionCode), traceId(request));
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
