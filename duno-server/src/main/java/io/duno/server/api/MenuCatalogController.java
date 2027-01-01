package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.navigation.MenuCatalogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Administrative API for the versioned workbench menu catalog. */
@RestController
@RequestMapping("/api/v1/system/menus")
public class MenuCatalogController {
    private final MenuCatalogService menus;

    public MenuCatalogController(MenuCatalogService menus) {
        this.menus = menus;
    }

    @GetMapping
    public ApiResponse<List<MenuCatalogService.MenuRecord>> list(HttpServletRequest request) {
        return ApiResponse.ok(menus.listAll(), traceId(request));
    }

    @PostMapping
    public ApiResponse<MenuCatalogService.MenuRecord> create(
            @Valid @RequestBody MenuWriteRequest body, HttpServletRequest request) {
        return ApiResponse.ok(menus.create(body.toCommand()), traceId(request));
    }

    @PutMapping("/{menuCode}")
    public ApiResponse<MenuCatalogService.MenuRecord> update(
            @PathVariable @NotBlank @Size(max = 64) String menuCode,
            @RequestBody @Valid MenuUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(menus.update(menuCode, body.expectedVersion(), body.toCommand()), traceId(request));
    }

    @PatchMapping("/{menuCode}/order")
    public ApiResponse<MenuCatalogService.MenuRecord> moveSibling(
            @PathVariable @NotBlank @Size(max = 64) String menuCode,
            @RequestBody @Valid MenuOrderRequest body, HttpServletRequest request) {
        return ApiResponse.ok(menus.moveSibling(menuCode, body.expectedVersion(), body.direction()), traceId(request));
    }

    @PatchMapping("/{menuCode}/status")
    public ApiResponse<MenuCatalogService.MenuRecord> changeStatus(
            @PathVariable @NotBlank @Size(max = 64) String menuCode,
            @RequestBody @Valid MenuStatusRequest body, HttpServletRequest request) {
        return ApiResponse.ok(menus.changeStatus(menuCode, body.expectedVersion(), body.status()), traceId(request));
    }

    public record MenuWriteRequest(
            @NotBlank @Size(max = 64) String code,
            @Size(max = 64) String parentCode,
            @NotBlank @Size(max = 128) String label,
            @NotBlank @Size(max = 64) String icon,
            @NotBlank @Size(max = 64) String pageKey,
            @Size(max = 128) String requiredPermissionCode,
            List<@Size(max = 128) String> requiredPermissionCodes,
            String permissionMatchMode,
            @Min(0) @Max(100000) int sortOrder) {
        MenuCatalogService.MenuWrite toCommand() {
            return new MenuCatalogService.MenuWrite(code, parentCode, label, icon, pageKey,
                    requiredPermissionCode, requiredPermissionCodes,
                    permissionMatchMode == null ? "ANY" : permissionMatchMode, sortOrder);
        }
    }

    public record MenuUpdateRequest(
            @Min(0) long expectedVersion,
            @NotBlank @Size(max = 64) String code,
            @Size(max = 64) String parentCode,
            @NotBlank @Size(max = 128) String label,
            @NotBlank @Size(max = 64) String icon,
            @NotBlank @Size(max = 64) String pageKey,
            @Size(max = 128) String requiredPermissionCode,
            List<@Size(max = 128) String> requiredPermissionCodes,
            String permissionMatchMode,
            @Min(0) @Max(100000) int sortOrder) {
        MenuCatalogService.MenuWrite toCommand() {
            return new MenuCatalogService.MenuWrite(code, parentCode, label, icon, pageKey,
                    requiredPermissionCode, requiredPermissionCodes,
                    permissionMatchMode == null ? "ANY" : permissionMatchMode, sortOrder);
        }
    }

    public record MenuOrderRequest(@Min(0) long expectedVersion,
                                   @NotBlank @Size(max = 8) String direction) { }

    public record MenuStatusRequest(@Min(0) long expectedVersion,
                                    @NotBlank @Size(max = 16) String status) { }

    private String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }
}
