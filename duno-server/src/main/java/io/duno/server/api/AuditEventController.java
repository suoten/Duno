package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.audit.AuditEventQueryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/audit/events")
public class AuditEventController {
    private final AuditEventQueryService queries;
    public AuditEventController(AuditEventQueryService queries) { this.queries = queries; }

    @GetMapping
    public ApiResponse<AuditEventQueryService.AuditPage> search(
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String actorUsername,
            @RequestParam(required = false) String subjectUsername,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        return ApiResponse.ok(queries.search(eventType, actorUsername, subjectUsername, from, to, page, size), traceId(request));
    }

    private String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String traceId ? traceId : "unknown";
    }
}
