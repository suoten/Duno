package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.UserQueryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/identity/users")
public class UserController {
    private final UserQueryService queries;

    public UserController(UserQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/{userId}")
    public ApiResponse<UserQueryService.UserSummary> get(
            @org.springframework.web.bind.annotation.PathVariable long userId,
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
