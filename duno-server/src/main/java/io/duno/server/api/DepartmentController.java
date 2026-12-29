package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.DepartmentManagementService;
import io.duno.server.identity.DepartmentQueryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/identity/departments")
public class DepartmentController {
    private final DepartmentQueryService queries;
    private final DepartmentManagementService management;

    public DepartmentController(DepartmentQueryService queries, DepartmentManagementService management) {
        this.queries = queries;
        this.management = management;
    }

    @GetMapping
    public ApiResponse<List<DepartmentQueryService.DepartmentSummary>> list(HttpServletRequest request) {
        return ApiResponse.ok(queries.listDepartments(), traceId(request));
    }

    @PostMapping
    public ApiResponse<Long> create(@Valid @RequestBody DepartmentCreateRequest body, HttpServletRequest request) {
        long id = management.create(body.departmentCode(), body.departmentName(), body.parentId(), body.sortOrder());
        return ApiResponse.ok(id, traceId(request));
    }

    @PutMapping("/{departmentId}")
    public ApiResponse<Boolean> update(@PathVariable long departmentId,
            @Valid @RequestBody DepartmentUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(management.update(departmentId, body.departmentName(),
                body.parentId(), body.sortOrder()), traceId(request));
    }

    @DeleteMapping("/{departmentId}")
    public ApiResponse<Boolean> disable(@PathVariable long departmentId, HttpServletRequest request) {
        return ApiResponse.ok(management.disable(departmentId), traceId(request));
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }

    public record DepartmentCreateRequest(@NotBlank @Size(max = 64) String departmentCode,
            @NotBlank @Size(max = 128) String departmentName, Long parentId, int sortOrder) { }
    public record DepartmentUpdateRequest(@NotBlank @Size(max = 128) String departmentName,
            Long parentId, int sortOrder) { }
}
