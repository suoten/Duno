package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.identity.PositionManagementService;
import io.duno.server.identity.PositionQueryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/identity/positions")
public class PositionController {
    private final PositionQueryService queries;
    private final PositionManagementService management;

    public PositionController(PositionQueryService queries, PositionManagementService management) {
        this.queries = queries;
        this.management = management;
    }

    @GetMapping
    public ApiResponse<List<PositionQueryService.PositionSummary>> list(HttpServletRequest request) {
        return ApiResponse.ok(queries.listPositions(), traceId(request));
    }

    @PostMapping
    public ApiResponse<Long> create(@Valid @RequestBody PositionCreateRequest body, HttpServletRequest request) {
        long id = management.create(body.positionCode(), body.positionName(), body.departmentId(), body.sortOrder());
        return ApiResponse.ok(id, traceId(request));
    }

    @PutMapping("/{positionId}")
    public ApiResponse<Boolean> update(@PathVariable long positionId,
            @Valid @RequestBody PositionUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(management.update(positionId, body.positionName(), body.sortOrder()), traceId(request));
    }

    @DeleteMapping("/{positionId}")
    public ApiResponse<Boolean> disable(@PathVariable long positionId, HttpServletRequest request) {
        return ApiResponse.ok(management.disable(positionId), traceId(request));
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }

    public record PositionCreateRequest(@NotBlank @Size(max = 64) String positionCode,
            @NotBlank @Size(max = 128) String positionName, long departmentId, int sortOrder) { }
    public record PositionUpdateRequest(@NotBlank @Size(max = 128) String positionName, int sortOrder) { }
}
