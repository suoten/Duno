package io.duno.server.api;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TraceIdFilterTest {
    private final TraceIdFilter filter = new TraceIdFilter();

    @Test
    void createsServerGeneratedTraceIdAndIgnoresClientSuppliedValue() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TraceIdFilter.TRACE_ID_HEADER, "attacker-controlled-id");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        String traceId = (String) request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        assertNotNull(traceId);
        assertTrue(traceId.matches("[a-f0-9]{32}"));
        assertNotEquals("attacker-controlled-id", traceId);
        assertEquals(traceId, response.getHeader(TraceIdFilter.TRACE_ID_HEADER));
        verify(chain).doFilter(request, response);
    }

    @Test
    void generatesDistinctIdentifiersForSeparateRequests() throws Exception {
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();

        filter.doFilter(new MockHttpServletRequest(), firstResponse, mock(FilterChain.class));
        filter.doFilter(new MockHttpServletRequest(), secondResponse, mock(FilterChain.class));

        assertNotEquals(firstResponse.getHeader(TraceIdFilter.TRACE_ID_HEADER),
                secondResponse.getHeader(TraceIdFilter.TRACE_ID_HEADER));
    }
}
