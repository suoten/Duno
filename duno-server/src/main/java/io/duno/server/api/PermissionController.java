package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.RoleQueryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/security/permissions")
public class PermissionController {
    private final RoleQueryService queries;

    public PermissionController(RoleQueryService queries) {
        this.queries = queries;
    }

    @GetMapping
    public ApiResponse<List<RoleQueryService.PermissionSummary>> list(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(queries.listPermissions(), traceId);
    }
}
