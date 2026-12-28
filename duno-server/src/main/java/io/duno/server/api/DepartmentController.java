package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.DepartmentQueryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/identity/departments")
public class DepartmentController {
    private final DepartmentQueryService queries;

    public DepartmentController(DepartmentQueryService queries) {
        this.queries = queries;
    }

    @GetMapping
    public ApiResponse<List<DepartmentQueryService.DepartmentSummary>> list(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(queries.listDepartments(), traceId);
    }
}
