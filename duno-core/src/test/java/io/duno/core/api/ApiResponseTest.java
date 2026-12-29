package io.duno.core.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ApiResponseTest {

    @Test
    void successResponseContainsPayloadAndTraceId() {
        var response = ApiResponse.ok("ready", "trace-1");

        assertTrue(response.success());
        assertEquals("OK", response.code());
        assertEquals("ready", response.data());
        assertEquals("trace-1", response.traceId());
        assertNotNull(response.timestamp());
    }

    @Test
    void failureResponseDoesNotExposePayload() {
        var response = ApiResponse.failure("INVALID_REQUEST", "请求无效", "trace-2");

        assertFalse(response.success());
        assertEquals("INVALID_REQUEST", response.code());
        assertNull(response.data());
        assertEquals("trace-2", response.traceId());
        assertNotNull(response.timestamp());
    }
}
