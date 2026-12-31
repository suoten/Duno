package io.duno.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserSessionRegistryFilterTest {
    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void registersMfaCompletedAuthenticatedSessionBeforeContinuing() throws Exception {
        UserSessionRegistryService sessions = mock(UserSessionRegistryService.class);
        UserSessionRegistryFilter filter = new UserSessionRegistryFilter(sessions);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.getSession(true);
        request.setRemoteAddr("192.0.2.5");
        request.addHeader("User-Agent", "Duno Test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("alice", null,
                        java.util.List.of(() -> DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)));
        when(sessions.touch("alice", request.getSession().getId(),
                request.getSession().getMaxInactiveInterval(), "192.0.2.5", "Duno Test")).thenReturn(true);

        filter.doFilter(request, response, chain);

        verify(sessions).touch("alice", request.getSession().getId(),
                request.getSession().getMaxInactiveInterval(), "192.0.2.5", "Duno Test");
        verify(chain).doFilter(request, response);
        assertEquals(HttpServletResponse.SC_OK, response.getStatus());
    }

    @Test
    void invalidatesSessionAndStopsRequestWhenRegistryReportsRevocation() throws Exception {
        UserSessionRegistryService sessions = mock(UserSessionRegistryService.class);
        UserSessionRegistryFilter filter = new UserSessionRegistryFilter(sessions);
        MockHttpServletRequest request = new MockHttpServletRequest();
        var session = request.getSession(true);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("alice", null,
                        java.util.List.of(() -> DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)));
        when(sessions.touch(eq("alice"), anyString(), anyInt(), any(), any())).thenReturn(false);

        filter.doFilter(request, response, chain);

        assertNull(request.getSession(false));
        assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void doesNotRegisterRestrictedMfaChallengeSession() throws Exception {
        UserSessionRegistryService sessions = mock(UserSessionRegistryService.class);
        UserSessionRegistryFilter filter = new UserSessionRegistryFilter(sessions);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.getSession(true);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("alice", null,
                        java.util.List.of(() -> "MFA_CHALLENGE")));

        filter.doFilter(request, response, chain);

        verifyNoInteractions(sessions);
        verify(chain).doFilter(request, response);
    }
}
