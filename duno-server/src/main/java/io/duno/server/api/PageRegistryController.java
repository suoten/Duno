package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.navigation.PageRegistryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Administrative API for safe, versioned internal page registrations. */
@RestController
@RequestMapping("/api/v1/system/pages")
public class PageRegistryController {
    private final PageRegistryService pages;

    public PageRegistryController(PageRegistryService pages) {
        this.pages = pages;
    }

    @GetMapping
    public ApiResponse<List<PageRegistryService.PageRecord>> list(HttpServletRequest request) {
        return ApiResponse.ok(pages.list(), traceId(request));
    }

    @PostMapping
    public ApiResponse<PageRegistryService.PageRecord> create(
            @Valid @RequestBody PageCreateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(pages.create(new PageRegistryService.PageWrite(
                body.pageKey(), body.routePath(), body.componentKey(), body.modelId(), body.label())), traceId(request));
    }

    @PutMapping("/{pageKey}")
    public ApiResponse<PageRegistryService.PageRecord> update(
            @PathVariable @NotBlank @Size(max = 64) String pageKey,
            @Valid @RequestBody PageUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(pages.update(pageKey, body.expectedVersion(),
                new PageRegistryService.PageUpdate(body.routePath(), body.label())), traceId(request));
    }

    @PatchMapping("/{pageKey}/status")
    public ApiResponse<PageRegistryService.PageRecord> changeStatus(
            @PathVariable @NotBlank @Size(max = 64) String pageKey,
            @Valid @RequestBody PageStatusRequest body, HttpServletRequest request) {
        return ApiResponse.ok(pages.changeStatus(pageKey, body.expectedVersion(), body.status()), traceId(request));
    }

    public record PageCreateRequest(@NotBlank @Size(max = 64) String pageKey,
                                    @NotBlank @Size(max = 160) String routePath,
                                    @NotBlank @Size(max = 32) String componentKey,
                                    Long modelId,
                                    @NotBlank @Size(max = 128) String label) { }
    public record PageUpdateRequest(@Min(0) long expectedVersion,
                                    @NotBlank @Size(max = 160) String routePath,
                                    @NotBlank @Size(max = 128) String label) { }
    public record PageStatusRequest(@Min(0) long expectedVersion,
                                     @NotBlank @Size(max = 16) String status) { }

    private String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
