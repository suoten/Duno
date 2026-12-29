package io.duno.server.security;

import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaChallengeSessionServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaChallengeSessionService service =
            new MfaChallengeSessionService(jdbc, new HttpSessionSecurityContextRepository());

    @BeforeEach
    void stubChallengeInsert() {
        when(jdbc.update(contains("INSERT INTO duno_mfa_login_challenge"),
                any(java.util.UUID.class), eq(42L), any(java.sql.Timestamp.class))).thenReturn(1);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void beginInvalidatesPreviousSessionAndPersistsChallengeOnlyAuthentication() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockHttpSession previous = (MockHttpSession) request.getSession(true);

        service.begin(request, response, 42L, "alice");

        assertTrue(previous.isInvalid());
        HttpSession session = request.getSession(false);
        assertNotNull(session);
        assertEquals(300, session.getMaxInactiveInterval());
        assertEquals(42L, service.requireChallengeUserId(request));
        org.mockito.ArgumentCaptor<java.util.UUID> challengeId =
                org.mockito.ArgumentCaptor.forClass(java.util.UUID.class);
        org.mockito.ArgumentCaptor<java.sql.Timestamp> expiresAt =
                org.mockito.ArgumentCaptor.forClass(java.sql.Timestamp.class);
        verify(jdbc).update(contains("DELETE FROM duno_mfa_login_challenge"));
        verify(jdbc).update(contains("INSERT INTO duno_mfa_login_challenge"),
                challengeId.capture(), eq(42L), expiresAt.capture());
        var principal = (MfaChallengeSessionService.ChallengePrincipal)
                session.getAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
        assertEquals(challengeId.getValue().toString(), principal.challengeId());
        assertEquals(expiresAt.getValue().getTime(), principal.expiresAtEpochMillis());
        assertTrue(expiresAt.getValue().toInstant().isAfter(java.time.Instant.now()));
        assertEquals(1, SecurityContextHolder.getContext().getAuthentication().getAuthorities().size());
        assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities()
                .stream().anyMatch(authority -> authority.getAuthority().equals("MFA_CHALLENGE")));
        Object persisted = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertInstanceOf(SecurityContext.class, persisted);
        assertEquals("MFA_CHALLENGE", ((SecurityContext) persisted).getAuthentication()
                .getAuthorities().iterator().next().getAuthority());
    }

    @Test
    void failedChallengePersistenceDoesNotDestroyExistingSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession previous = (MockHttpSession) request.getSession(true);
        when(jdbc.update(contains("INSERT INTO duno_mfa_login_challenge"),
                any(java.util.UUID.class), eq(42L), any(java.sql.Timestamp.class))).thenReturn(0);

        assertThrows(IllegalStateException.class,
                () -> service.begin(request, new MockHttpServletResponse(), 42L, "alice"));

        assertFalse(previous.isInvalid());
        assertSame(previous, request.getSession(false));
        verify(jdbc).update(contains("INSERT INTO duno_mfa_login_challenge"),
                any(java.util.UUID.class), eq(42L), any(java.sql.Timestamp.class));
    }

    @Test
    void rejectsMissingAuthentication() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
    }

    @Test
    void rejectsSessionWithoutMatchingChallengePrincipal() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, new MockHttpServletResponse(), 42L, "alice");
        request.getSession(false).removeAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
        assertNull(request.getSession(false));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void rejectsChallengePrincipalWhenSessionAndSecurityContextDoNotMatch() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        service.begin(request, response, 42L, "alice");
        MockHttpSession session = (MockHttpSession) request.getSession(false);
        var stored = (MfaChallengeSessionService.ChallengePrincipal)
                session.getAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
        var forgedContextPrincipal = new MfaChallengeSessionService.ChallengePrincipal(
                stored.userId(), stored.username(), "different-challenge", stored.expiresAtEpochMillis());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                forgedContextPrincipal, null,
                java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        MfaChallengeSessionService.AUTHORITY))));
        SecurityContextHolder.setContext(context);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
        assertTrue(session.isInvalid());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void rejectsChallengeAuthenticationThatAlsoHasApplicationAuthority() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, new MockHttpServletResponse(), 42L, "alice");
        var principal = (MfaChallengeSessionService.ChallengePrincipal)
                request.getSession(false).getAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                principal, null, java.util.List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        MfaChallengeSessionService.AUTHORITY),
                new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))));
        SecurityContextHolder.setContext(context);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
        assertNotNull(request.getSession(false));
    }

    @Test
    void staleChallengeRequestCannotInvalidateSessionAlreadyPromotedByConcurrentRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, new MockHttpServletResponse(), 42L, "alice");
        MockHttpSession session = (MockHttpSession) request.getSession(false);

        SecurityContext fullContext = SecurityContextHolder.createEmptyContext();
        fullContext.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                org.springframework.security.core.userdetails.User.withUsername("alice").password("").authorities(
                        DunoUserDetailsService.MFA_COMPLETE_AUTHORITY).build(),
                null,
                java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, fullContext);
        session.removeAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
        assertFalse(session.isInvalid());
    }

    @Test
    void invalidatedSessionIsReportedAsMissingChallengeRatherThanServerError() {
        MockHttpServletRequest initialRequest = new MockHttpServletRequest();
        service.begin(initialRequest, new MockHttpServletResponse(), 42L, "alice");
        MockHttpSession invalidated = (MockHttpSession) initialRequest.getSession(false);
        invalidated.invalidate();

        jakarta.servlet.http.HttpServletRequest staleRequest =
                org.mockito.Mockito.mock(jakarta.servlet.http.HttpServletRequest.class);
        org.mockito.Mockito.when(staleRequest.getSession(false)).thenReturn(invalidated);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(staleRequest));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void rejectsExpiredChallengeAndInvalidatesSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, new MockHttpServletResponse(), 42L, "alice");
        var principal = (MfaChallengeSessionService.ChallengePrincipal)
                request.getSession(false).getAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
        var expired = new MfaChallengeSessionService.ChallengePrincipal(
                principal.userId(), principal.username(), principal.challengeId(), 1L);
        request.getSession(false).setAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE, expired);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
        assertNull(request.getSession(false));
    }

    @Test
    void clearInvalidatesSessionAndSecurityContext() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, new MockHttpServletResponse(), 42L, "alice");
        MockHttpSession session = (MockHttpSession) request.getSession(false);

        service.clear(request);

        assertTrue(session.isInvalid());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void rejectsInvalidAccountBeforeCreatingSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertThrows(IllegalArgumentException.class,
                () -> service.begin(request, new MockHttpServletResponse(), 0L, "alice"));
        assertNull(request.getSession(false));
        verifyNoInteractions(jdbc);
    }
}
