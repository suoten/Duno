package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.UserQueryService;
import io.duno.server.identity.UserStatusManagementService;
import io.duno.server.identity.UserDepartmentAssignmentService;
import io.duno.server.identity.UserManagementService;
import io.duno.server.identity.UserLoginLockRecoveryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/identity/users")
public class UserController {
    private final UserQueryService queries;
    private final UserStatusManagementService statusManagement;
    private final UserDepartmentAssignmentService departmentAssignments;
    private final UserManagementService management;
    private final UserLoginLockRecoveryService lockRecovery;

    public UserController(UserQueryService queries, UserStatusManagementService statusManagement,
                          UserDepartmentAssignmentService departmentAssignments, UserManagementService management,
                          UserLoginLockRecoveryService lockRecovery) {
        this.queries = queries;
        this.statusManagement = statusManagement;
        this.departmentAssignments = departmentAssignments;
        this.management = management;
        this.lockRecovery = lockRecovery;
    }

    @PostMapping
    public ApiResponse<UserManagementService.CreatedUser> create(
            @Valid @RequestBody UserCreateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(management.create(body.username(), body.displayName(),
                body.departmentId()), traceId(request));
    }

    @PostMapping("/{userId}/setup-token")
    public ApiResponse<UserManagementService.CreatedUser> reissueSetupToken(
            @PathVariable long userId, HttpServletRequest request) {
        return ApiResponse.ok(management.reissueSetupToken(userId), traceId(request));
    }

    @PostMapping("/activate")
    public ApiResponse<Void> activate(@Valid @RequestBody ActivationRequest body, HttpServletRequest request) {
        management.activate(body.token(), body.newPassword());
        return ApiResponse.ok(null, traceId(request));
    }

    public record UserCreateRequest(@NotBlank @jakarta.validation.constraints.Size(max = 64) String username,
            @NotBlank @jakarta.validation.constraints.Size(max = 128) String displayName,
            @jakarta.validation.constraints.Positive Long departmentId) { }

    public record ActivationRequest(@NotBlank String token,
            @NotBlank @jakarta.validation.constraints.Size(min = 12, max = 128) String newPassword) { }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }

    @PostMapping("/{userId}/unlock")
    public ApiResponse<Boolean> unlockLogin(@PathVariable long userId, HttpServletRequest request) {
        return ApiResponse.ok(lockRecovery.unlock(userId), traceId(request));
    }

    @PatchMapping("/{userId}/status")
    public ApiResponse<Boolean> changeStatus(
            @PathVariable long userId,
            @Valid @RequestBody StatusChangeRequest body,
            HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(statusManagement.changeStatus(userId, body.status()), traceId);
    }

    @PatchMapping("/{userId}/department")
    public ApiResponse<Boolean> changeDepartment(
            @PathVariable long userId,
            @Valid @RequestBody DepartmentChangeRequest body,
            HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(departmentAssignments.assign(userId, body.departmentId()), traceId);
    }

    public record DepartmentChangeRequest(@jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Positive Long departmentId) {
    }

    public record StatusChangeRequest(@NotBlank String status) {
    }

    @GetMapping("/{userId}")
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
