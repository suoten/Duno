package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.audit.AuditEventQueryService;
import io.duno.server.audit.AuditEventExportService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/audit/events")
public class AuditEventController {
    private final AuditEventQueryService queries;
    private final AuditEventExportService exports;
    public AuditEventController(AuditEventQueryService queries, AuditEventExportService exports) {
        this.queries = queries;
        this.exports = exports;
    }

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

    @GetMapping(value = "/export", produces = "text/csv")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String actorUsername,
            @RequestParam(required = false) String subjectUsername,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to) {
        byte[] csv = exports.exportCsv(eventType, actorUsername, subjectUsername, from, to);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"duno-audit-events.csv\"")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "no-store, max-age=0")
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(csv);
    }

    private String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String traceId ? traceId : "unknown";
    }
}
