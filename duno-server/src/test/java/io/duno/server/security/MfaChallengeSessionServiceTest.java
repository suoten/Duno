package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MfaChallengeSessionServiceTest {
    private final MfaChallengeSessionService service = new MfaChallengeSessionService();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void beginInvalidatesPreviousSessionAndCreatesChallengeOnlyAuthentication() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        HttpSession previous = request.getSession(true);

        service.begin(request, 42L, "alice");

        assertThrows(IllegalStateException.class, previous::getId);
        HttpSession session = request.getSession(false);
        assertNotNull(session);
        assertEquals(300, session.getMaxInactiveInterval());
        assertEquals(42L, service.requireChallengeUserId(request));
        assertEquals(1, SecurityContextHolder.getContext().getAuthentication().getAuthorities().size());
        assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities()
                .stream().anyMatch(authority -> authority.getAuthority().equals("MFA_CHALLENGE")));
    }

    @Test
    void rejectsMissingAuthentication() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
    }

    @Test
    void rejectsSessionWithoutMatchingChallengePrincipal() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, 42L, "alice");
        request.getSession(false).removeAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);

        assertThrows(MfaChallengeRequiredException.class, () -> service.requireChallengeUserId(request));
        assertNull(request.getSession(false));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void rejectsExpiredChallengeAndInvalidatesSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        service.begin(request, 42L, "alice");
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
        service.begin(request, 42L, "alice");
        HttpSession session = request.getSession(false);

        service.clear(request);

        assertThrows(IllegalStateException.class, session::getId);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void rejectsInvalidAccountBeforeCreatingSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertThrows(IllegalArgumentException.class, () -> service.begin(request, 0L, "alice"));
        assertNull(request.getSession(false));
    }
}
