package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.navigation.NavigationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Server-filtered navigation metadata for the authenticated workbench. */
@RestController
@RequestMapping("/api/v1/system/navigation")
public class NavigationController {
    private final NavigationService navigation;

    public NavigationController(NavigationService navigation) {
        this.navigation = navigation;
    }

    @GetMapping
    public ApiResponse<NavigationService.NavigationResponse> current(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        String traceId = value instanceof String id ? id : "unknown";
        return ApiResponse.ok(navigation.currentNavigation(), traceId);
    }
}
