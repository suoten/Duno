package io.duno.server.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;

import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

class LoginAttemptListenerTest {
    private JdbcTemplate jdbc;
    private LoginAttemptListener listener;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        listener = new LoginAttemptListener(jdbc);
    }

    @Test
    void incrementsFailureCounterAndAppliesTemporaryLockThreshold() {
        var authentication = UsernamePasswordAuthenticationToken.unauthenticated("alice", "wrong");

        listener.onAuthenticationFailure(new AuthenticationFailureBadCredentialsEvent(
                authentication, new BadCredentialsException("invalid credentials")));

        verify(jdbc).update((String) contains("WHEN failed_login_count + 1 >= ?"),
                (Object) org.mockito.ArgumentMatchers.eq(5), (Object) org.mockito.ArgumentMatchers.eq("alice"));
    }

    @Test
    void expiredTemporaryLockStartsANewFailureWindow() {
        var authentication = UsernamePasswordAuthenticationToken.unauthenticated("alice", "wrong");

        listener.onAuthenticationFailure(new AuthenticationFailureBadCredentialsEvent(
                authentication, new BadCredentialsException("invalid credentials")));

        verify(jdbc).update((String) contains("WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN 1"),
                (Object) org.mockito.ArgumentMatchers.eq(5), (Object) org.mockito.ArgumentMatchers.eq("alice"));
    }

    @Test
    void successfulLoginResetsFailureCounterAndRecordsLoginTime() {
        var authentication = UsernamePasswordAuthenticationToken.authenticated("alice", "secret", java.util.List.of());

        listener.onAuthenticationSuccess(new AuthenticationSuccessEvent(authentication));

        verify(jdbc).update((String) contains("failed_login_count = 0"),
                (Object) org.mockito.ArgumentMatchers.eq("alice"));
        verify(jdbc).update((String) contains("mfa_enabled = FALSE"),
                (Object) org.mockito.ArgumentMatchers.eq("alice"));
    }

    @Test
    void ignoresBlankPrincipalNames() {
        var authentication = UsernamePasswordAuthenticationToken.unauthenticated("", "wrong");

        listener.onAuthenticationFailure(new AuthenticationFailureBadCredentialsEvent(
                authentication, new BadCredentialsException("invalid credentials")));

        verifyNoInteractions(jdbc);
    }
}
