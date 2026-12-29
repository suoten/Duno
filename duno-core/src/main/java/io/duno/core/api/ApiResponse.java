package io.duno.core.api;

import java.time.Instant;

/**
 * Stable envelope for API responses.
 *
 * @param <T> payload type
 */
public record ApiResponse<T>(
        boolean success,
        String code,
        String message,
        T data,
        String traceId,
        Instant timestamp
) {
    public static <T> ApiResponse<T> ok(T data, String traceId) {
        return new ApiResponse<>(true, "OK", "操作成功", data, traceId, Instant.now());
    }

    public static <T> ApiResponse<T> failure(String code, String message, String traceId) {
        return new ApiResponse<>(false, code, message, null, traceId, Instant.now());
    }
}
