package io.duno.server.api;

import io.duno.server.security.DunoUserDetailsService;
import io.duno.server.security.SecurityConfig;
import io.duno.server.security.UserSessionRegistryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(UserSessionController.class)
@Import({SecurityConfig.class, TraceIdFilter.class, GlobalExceptionHandler.class})
class UserSessionSecurityConfigTest {
    @Autowired
    private MockMvc mvc;

    @MockBean
    private UserSessionRegistryService sessions;

    @BeforeEach
    void allowAuthenticatedSessionTouches() {
        when(sessions.touch(anyString(), anyString(), anyInt(), any(), any())).thenReturn(true);
    }

    @Test
    void sessionInventoryRequiresFullAuthentication() throws Exception {
        mvc.perform(get("/api/v1/security/sessions")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/security/sessions")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isOk());
    }

    @Test
    void inventoryIsAccountScopedAndMarksTheCurrentSession() throws Exception {
        MockHttpSession session = new MockHttpSession();
        when(sessions.touch(eq("alice"), anyString(), anyInt(), any(), any())).thenReturn(true);
        when(sessions.list("alice", session.getId())).thenReturn(List.of(
                new UserSessionRegistryService.SessionView("a".repeat(64),
                        java.time.Instant.parse("2026-01-01T00:00:00Z"),
                        java.time.Instant.parse("2026-01-01T00:05:00Z"),
                        java.time.Instant.parse("2026-01-01T00:30:00Z"),
                        "192.0.2.10", "Duno", false, true)));

        mvc.perform(get("/api/v1/security/sessions")
                        .session(session)
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].current").value(true))
                .andExpect(jsonPath("$.data[0].sessionToken").value("a".repeat(64)));

        verify(sessions).list("alice", session.getId());
    }

    @Test
    void normalLogoutAlsoRevokesTheRegisteredSession() throws Exception {
        MockHttpSession session = new MockHttpSession();
        String token = UserSessionRegistryService.digest(session.getId());
        when(sessions.revoke("alice", token)).thenReturn(true);

        mvc.perform(post("/logout")
                        .session(session)
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection());

        verify(sessions).revoke("alice", token);
        org.junit.jupiter.api.Assertions.assertTrue(session.isInvalid());
    }

    @Test
    void revocationRequiresCsrfAndOnlyInvalidatesTheCurrentSessionWhenItsOwnTokenMatches() throws Exception {
        MockHttpSession session = new MockHttpSession();
        String token = UserSessionRegistryService.digest(session.getId());
        when(sessions.touch(eq("alice"), anyString(), anyInt(), any(), any())).thenReturn(true);
        when(sessions.revoke("alice", token)).thenReturn(true);

        mvc.perform(post("/api/v1/security/sessions/{token}/revoke", token)
                        .session(session)
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/sessions/{token}/revoke", token)
                        .session(session)
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)))
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(true));

        verify(sessions).revoke("alice", token);
        org.junit.jupiter.api.Assertions.assertTrue(session.isInvalid());
    }
}
