package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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

    @Test
    void sessionPromotionIsDeferredUntilTransactionCommit() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        jakarta.servlet.ServletContext servletContext = mock(jakarta.servlet.ServletContext.class);
        when(request.getSession(false)).thenReturn(session);
        when(request.getServletContext()).thenReturn(servletContext);
        when(servletContext.getSessionTimeout()).thenReturn(30);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(true);
        when(jdbc.update(contains("last_login_at"), eq(73L))).thenReturn(1);
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(73L)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0);
                    org.springframework.jdbc.core.RowMapper mapper = invocation.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    if (sql.contains("SELECT id, username")) {
                        when(rs.getLong("id")).thenReturn(73L);
                        when(rs.getString("username")).thenReturn("alice");
                    } else {
                        when(rs.getString("role_code")).thenReturn("ADMIN");
                    }
                    return java.util.List.of(mapper.mapRow(rs, 0));
                });

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertTrue(service.complete(request, response, "123456"));
            verify(request, never()).changeSessionId();
            verify(repository, never()).saveContext(any(), any(), any());

            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);

            verify(request).changeSessionId();
            verify(repository).saveContext(any(), eq(request), eq(response));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void concurrentCompletionFromSeparateRequestsIsRejectedUntilTransactionCompletes() {
        HttpServletRequest firstRequest = mock(HttpServletRequest.class);
        HttpServletRequest secondRequest = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        org.springframework.mock.web.MockHttpSession session = new org.springframework.mock.web.MockHttpSession();
        when(firstRequest.getSession(false)).thenReturn(session);
        when(secondRequest.getSession(false)).thenReturn(session);
        when(sessions.requireChallengeUserId(firstRequest)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(false);

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertFalse(service.complete(firstRequest, response, "123456"));
            assertEquals(Boolean.TRUE, session.getAttribute(
                    MfaLoginCompletionService.class.getName() + ".COMPLETION_IN_PROGRESS"));
            assertFalse(service.complete(secondRequest, response, "654321"));
            verify(challenges, times(1)).verify(eq(73L), anyString());
            verify(sessions, never()).requireChallengeUserId(secondRequest);

            TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                    sync.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_COMMITTED));
            assertNull(session.getAttribute(
                    MfaLoginCompletionService.class.getName() + ".COMPLETION_IN_PROGRESS"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void completionMarkerIsClearedAfterTransactionRollback() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        org.springframework.mock.web.MockHttpSession session = new org.springframework.mock.web.MockHttpSession();
        when(request.getSession(false)).thenReturn(session);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(false);

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertFalse(service.complete(request, response, "123456"));
            assertEquals(Boolean.TRUE, session.getAttribute(
                    MfaLoginCompletionService.class.getName() + ".COMPLETION_IN_PROGRESS"));

            TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                    sync.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK));
            assertNull(session.getAttribute(
                    MfaLoginCompletionService.class.getName() + ".COMPLETION_IN_PROGRESS"));
            verify(request, never()).changeSessionId();
            verify(repository, never()).saveContext(any(), any(), any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void recoveryCodeConsumptionAndTotpReplayProtectionJoinCompletionTransaction() throws Exception {
        org.springframework.transaction.annotation.Transactional recovery =
                MfaRecoveryCodeService.class.getMethod("consume", long.class, String.class)
                        .getAnnotation(org.springframework.transaction.annotation.Transactional.class);
        org.springframework.transaction.annotation.Transactional replay =
                MfaTotpReplayProtectionService.class.getMethod("consumeStep", long.class, long.class)
                        .getAnnotation(org.springframework.transaction.annotation.Transactional.class);

        assertNotNull(recovery);
        assertNotNull(replay);
        assertEquals(org.springframework.transaction.annotation.Propagation.REQUIRED, recovery.propagation());
        assertEquals(org.springframework.transaction.annotation.Propagation.REQUIRED, replay.propagation());
    }

    @Test
    void completionRunsInTransactionToSerializeRoleSnapshotWithRoleChanges() throws Exception {
        assertNotNull(MfaLoginCompletionService.class
                .getMethod("complete", HttpServletRequest.class, HttpServletResponse.class, String.class)
                .getAnnotation(Transactional.class));
    }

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
    void validFactorReloadsRolesAndPromotesToFullAuthentication() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        jakarta.servlet.ServletContext servletContext = mock(jakarta.servlet.ServletContext.class);
        when(request.getSession(false)).thenReturn(session);
        when(request.getServletContext()).thenReturn(servletContext);
        when(servletContext.getSessionTimeout()).thenReturn(30);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(true);
        when(jdbc.update(contains("last_login_at"), eq(73L))).thenReturn(1);
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(73L)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0);
                    org.springframework.jdbc.core.RowMapper mapper = invocation.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    if (sql.contains("SELECT id, username")) {
                        when(rs.getLong("id")).thenReturn(73L);
                        when(rs.getString("username")).thenReturn("alice");
                    } else {
                        when(rs.getString("role_code")).thenReturn("ADMIN");
                    }
                    return java.util.List.of(mapper.mapRow(rs, 0));
                });

        assertTrue(service.complete(request, response, "123456"));

        org.springframework.security.core.Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(authentication);
        assertTrue(authentication.isAuthenticated());
        assertTrue(authentication.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals(
                        DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)));
        assertTrue(authentication.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals("ROLE_ADMIN")));
        verify(request).changeSessionId();
        verify(session).removeAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
        verify(session).setMaxInactiveInterval(1800);
        verify(repository).saveContext(any(), eq(request), eq(response));
        verify(jdbc).update(contains("last_login_at"), eq(73L));
        verify(jdbc).update(contains("MFA_LOGIN_SUCCEEDED"), eq(73L), eq(73L), eq("TOTP"));
        verify(challenges).recordSuccessfulLogin(73L);
        org.mockito.InOrder order = inOrder(jdbc);
        order.verify(jdbc).update(contains("last_login_at"), eq(73L));
        order.verify(jdbc).query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(73L));
    }

    @Test
    void accountDisabledAfterFactorVerificationIsNotAuditedAsSuccessfulLogin() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(true);
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(73L)))
                .thenReturn(java.util.List.of());

        assertFalse(service.complete(request, response, "123456"));

        verify(sessions).clear(request);
        verify(jdbc, never()).update(contains("MFA_LOGIN_SUCCEEDED"), anyLong(), anyLong(), anyString());
        verify(challenges, never()).recordSuccessfulLogin(anyLong());
        verify(repository, never()).saveContext(any(), any(), any());
        verify(request, never()).changeSessionId();
    }

    @Test
    void accountBecomingIneligibleAtFinalPromotionUpdateCannotReceiveFullSession() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(1);
        when(challenges.verify(73L, "123456")).thenReturn(true);
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(73L)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0);
                    org.springframework.jdbc.core.RowMapper mapper = invocation.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    if (sql.contains("SELECT id, username")) {
                        when(rs.getLong("id")).thenReturn(73L);
                        when(rs.getString("username")).thenReturn("alice");
                    } else {
                        when(rs.getString("role_code")).thenReturn("ADMIN");
                    }
                    return java.util.List.of(mapper.mapRow(rs, 0));
                });
        // The guarded UPDATE affects no row because the account was disabled,
        // locked, or had MFA changed after the preceding account read.
        when(jdbc.update(contains("last_login_at"), eq(73L))).thenReturn(0);

        assertFalse(service.complete(request, response, "123456"));

        verify(sessions).clear(request);
        verify(jdbc, never()).update(contains("MFA_LOGIN_SUCCEEDED"), anyLong(), anyLong(), anyString());
        verify(repository, never()).saveContext(any(), any(), any());
        verify(request, never()).changeSessionId();
    }

    @Test
    void accountThatBecomesIneligibleClearsChallengeWithoutVerifyingFactor() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        when(request.getSession(false)).thenReturn(session);
        when(sessions.requireChallengeUserId(request)).thenReturn(73L);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(73L))).thenReturn(0);

        assertFalse(service.complete(request, response, "123456"));

        verify(sessions).clear(request);
        verifyNoInteractions(challenges);
        verify(repository, never()).saveContext(any(), any(), any());
        verify(request, never()).changeSessionId();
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
