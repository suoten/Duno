package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.developer.RestoreRehearsalService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/developer/backup-artifacts/{artifactId}/restore-rehearsals")
public class RestoreRehearsalController {
    private final RestoreRehearsalService rehearsals;

    public RestoreRehearsalController(RestoreRehearsalService rehearsals) {
        this.rehearsals = rehearsals;
    }

    @GetMapping
    public ApiResponse<List<RestoreRehearsalService.RestoreRehearsal>> list(
            @PathVariable long artifactId, @RequestParam(defaultValue = "100") @Min(1) int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(rehearsals.list(artifactId, limit), traceId(request));
    }

    @PostMapping
    public ApiResponse<RestoreRehearsalService.RestoreRehearsal> record(
            @PathVariable long artifactId, @Valid @RequestBody RehearsalRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(rehearsals.record(artifactId, body.environmentName(),
                body.reportedResult(), body.evidenceReference(), body.notes()), traceId(request));
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }

    public record RehearsalRequest(@NotBlank @Size(max = 80) String environmentName,
                                   @NotBlank String reportedResult,
                                   @NotBlank @Size(max = 512) String evidenceReference,
                                   @Size(max = 2000) String notes) { }
}
