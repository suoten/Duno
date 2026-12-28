package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.UserQueryService;
import io.duno.server.identity.UserStatusManagementService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/identity/users")
public class UserController {
    private final UserQueryService queries;\n    private final UserStatusManagementService statusManagement;

    public UserController(UserQueryService queries) {
        this.queries = queries;
    }

    @PatchMapping("/{userId}/status")\n    public ApiResponse<Boolean> changeStatus(\n            @PathVariable long userId, @RequestBody StatusChangeRequest body,\n            HttpServletRequest request) {\n        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);\n        String traceId = value instanceof String id ? id : "unknown";\n        return ApiResponse.ok(statusManagement.changeStatus(userId, body.status()), traceId);\n    }\n\n    public record StatusChangeRequest(String status) {\n    }\n\n    @GetMapping("/{userId}")
    public ApiResponse<UserQueryService.UserSummary> get(
            @PathVariable long userId,
            HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(queries.getUser(userId), traceId);
    }

    @GetMapping
    public ApiResponse<UserQueryService.UserPage> search(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long departmentId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(queries.searchUsers(keyword, status, departmentId, page, size), traceId);
    }
}
