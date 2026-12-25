package io.duno.server.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;

import static org.mockito.ArgumentMatchers.*;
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

        listener.onAuthenticationFailure(new AuthenticationFailureBadCredentialsEvent(authentication));

        verify(jdbc).update(contains("failed_login_count = failed_login_count + 1"),
                eq(5), eq("alice"));
        verify(jdbc, never()).update(contains("password_hash"), any());
    }

    @Test
    void successfulLoginResetsFailureCounterAndRecordsLoginTime() {
        var authentication = UsernamePasswordAuthenticationToken.authenticated("alice", "secret", java.util.List.of());

        listener.onAuthenticationSuccess(new AuthenticationSuccessEvent(authentication));

        verify(jdbc).update(contains("failed_login_count = 0"), eq("alice"));
    }

    @Test
    void ignoresBlankPrincipalNames() {
        var authentication = UsernamePasswordAuthenticationToken.unauthenticated("", "wrong");

        listener.onAuthenticationFailure(new AuthenticationFailureBadCredentialsEvent(authentication));

        verifyNoInteractions(jdbc);
    }
}
