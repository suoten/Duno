package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.UserDataScopeService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/security/roles")
public class RoleDataScopeController {
    private final UserDataScopeService scopes;

    public RoleDataScopeController(UserDataScopeService scopes) {
        this.scopes = scopes;
    }

    @GetMapping("/{roleCode}/data-scope")
    public ApiResponse<UserDataScopeService.RoleScope> get(
            @PathVariable @NotBlank @Size(max = 64) String roleCode,
            HttpServletRequest request) {
        return ApiResponse.ok(scopes.roleScope(roleCode), traceId(request));
    }

    @PutMapping("/{roleCode}/data-scope")
    public ApiResponse<Boolean> update(
            @PathVariable @NotBlank @Size(max = 64) String roleCode,
            @Valid @RequestBody UpdateRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(scopes.updateRoleScope(roleCode, body.scopeType()), traceId(request));
    }

    public record UpdateRequest(@NotBlank @Size(max = 32) String scopeType) { }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
