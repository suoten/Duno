package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.RolePermissionManagementService;
import io.duno.server.identity.RoleQueryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.validation.annotation.Validated;

import java.util.List;
import java.util.Map;

@RestController
@Validated
@RequestMapping("/api/v1/security/roles")
public class RoleController {
    private final RoleQueryService queries;
    private final RolePermissionManagementService permissions;

    public RoleController(RoleQueryService queries, RolePermissionManagementService permissions) {
        this.queries = queries;
        this.permissions = permissions;
    }

    @GetMapping
    public ApiResponse<List<RoleQueryService.RoleSummary>> list(HttpServletRequest request) {
        return ApiResponse.ok(queries.listRoles(), traceId(request));
    }

    @GetMapping("/{roleCode}")
    public ApiResponse<RoleQueryService.RoleDetail> detail(
            @PathVariable @NotBlank @Size(max = 64) String roleCode,
            HttpServletRequest request) {
        return ApiResponse.ok(queries.getRole(roleCode), traceId(request));
    }

    @PutMapping("/{roleCode}/permissions/{permissionCode}")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> grant(
            @PathVariable @NotBlank @Size(max = 64) String roleCode,
            @PathVariable @NotBlank @Size(max = 128) String permissionCode,
            HttpServletRequest request) {
        boolean changed = permissions.grant(roleCode, permissionCode);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("changed", changed), traceId(request)));
    }

    @DeleteMapping("/{roleCode}/permissions/{permissionCode}")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> revoke(
            @PathVariable @NotBlank @Size(max = 64) String roleCode,
            @PathVariable @NotBlank @Size(max = 128) String permissionCode,
            HttpServletRequest request) {
        boolean changed = permissions.revoke(roleCode, permissionCode);
        return ResponseEntity.ok(ApiResponse.ok(Map.of("changed", changed), traceId(request)));
    }

    private String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String traceId ? traceId : "unknown";
    }
}
