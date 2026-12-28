package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaLoginCompletionServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaChallengeSessionService sessions = mock(MfaChallengeSessionService.class);
    private final MfaLoginChallengeService challenges = mock(MfaLoginChallengeService.class);
    private final SecurityContextRepository repository = mock(SecurityContextRepository.class);
    private final MfaLoginCompletionService service =
            new MfaLoginCompletionService(jdbc, sessions, challenges, repository);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectedFactorDoesNotLoadRolesOrPromoteAuthentication() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(false);

        assertFalse(service.complete(request, response, "123456"));

        verify(jdbc, never()).query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        verify(repository, never()).saveContext(any(), any(), any());
        verify(sessions, never()).clear(request);
    }

    @Test
    void requiresExistingRestrictedChallengeBeforeVerifyingFactor() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(sessions.requireChallengeUserId(request)).thenThrow(new MfaChallengeRequiredException());

        assertThrows(MfaChallengeRequiredException.class,
                () -> service.complete(request, response, "123456"));

        verifyNoInteractions(challenges, jdbc, repository);
    }
}
